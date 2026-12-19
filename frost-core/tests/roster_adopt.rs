//! Roster bootstrap, adoption and summary tests (no network).
//!
//! These exercise the exact validation the live roster exchanges use: signed
//! hellos bound to room/purpose/ceremony/slot, duplicate slot and duplicate
//! identity rejection, adoption group-key/verifying-share checks, never-rebind
//! merging and the UI summary JSON.

use std::collections::BTreeMap;

use frost_core_prototype::identity::{Envelope, Identity};
use frost_core_prototype::roster::{
    summary_json, validate_roster_slots, Roster, RosterSlot, ROSTER_VERSION,
};
use frost_core_prototype::roster_hello::{self, RosterHello};

/// Build the relay `msg` frame exactly as the relay would fan it out.
fn relay_msg(room: &str, from: u16, hello: &RosterHello, id: &Identity) -> serde_json::Value {
    let env = Envelope::new(
        room.to_string(),
        roster_hello::KIND.to_string(),
        None,
        None,
        from,
        hello.payload().expect("hello payload"),
    )
    .sign(id);
    serde_json::json!({
        "op": "msg",
        "seq": 1,
        "from": from,
        "kind": roster_hello::KIND,
        "to": null,
        "id": null,
        "payload": env.payload,
        "identity": env.identity,
        "sig": env.sig,
    })
}

fn sealed_hello(
    purpose: &str,
    ceremony: &str,
    room: &str,
    slot: u16,
    id: &Identity,
) -> RosterHello {
    let mut hello = RosterHello::new(purpose, ceremony, room, slot, id, None, None);
    hello.seal(id);
    hello
}

fn accepted(
    room: &str,
    slot: u16,
    hello: &RosterHello,
    id: &Identity,
    purpose: &str,
    ceremony: &str,
    max_signers: u16,
) -> Result<(u16, RosterHello), frost_core_prototype::uniffi_api::FfiError> {
    let msg = relay_msg(room, slot, hello, id);
    RosterHello::from_message(room, &msg, 0, purpose, ceremony, max_signers)
        .map(|opt| opt.expect("hello must be accepted"))
}

#[test]
fn bootstrap_roster_from_three_signed_hellos() {
    let room = "ab".repeat(16);
    let ceremony = roster_hello::bootstrap_ceremony_id(&room, 3, 2);
    let ids: Vec<Identity> = (0..3).map(|_| Identity::generate()).collect();
    let pubs: Vec<String> = ids.iter().map(|i| i.public_hex()).collect();

    let mut bindings: BTreeMap<u16, String> = BTreeMap::new();
    for (index, id) in ids.iter().enumerate() {
        let slot = (index as u16) + 1;
        let hello = sealed_hello(roster_hello::PURPOSE_BOOTSTRAP, &ceremony, &room, slot, id);
        let (from, parsed) = accepted(
            &room,
            slot,
            &hello,
            id,
            roster_hello::PURPOSE_BOOTSTRAP,
            &ceremony,
            3,
        )
        .expect("valid hello accepted");
        assert_eq!(from, slot);
        let normalized =
            roster_hello::check_binding(&bindings, slot, &parsed.identity_pub).expect("binding");
        bindings.insert(slot, normalized);
    }

    assert_eq!(bindings.len(), 3);
    let slots: Vec<RosterSlot> = (1..=3)
        .map(|slot| RosterSlot {
            slot,
            identity_pub: bindings[&slot].clone(),
            verifying_share: String::new(),
        })
        .collect();
    validate_roster_slots(&slots, 3).expect("a complete, distinct roster");
    assert_eq!(slots[0].identity_pub, pubs[0]);
    assert_eq!(slots[2].identity_pub, pubs[2]);
}

#[test]
fn duplicate_slot_is_rejected() {
    let room = "cd".repeat(16);
    let ceremony = roster_hello::bootstrap_ceremony_id(&room, 3, 2);
    let first = Identity::generate();
    let second = Identity::generate();

    let mut bindings: BTreeMap<u16, String> = BTreeMap::new();
    let hello = sealed_hello(roster_hello::PURPOSE_BOOTSTRAP, &ceremony, &room, 1, &first);
    let (_, parsed) = accepted(
        &room,
        1,
        &hello,
        &first,
        roster_hello::PURPOSE_BOOTSTRAP,
        &ceremony,
        3,
    )
    .expect("first hello");
    let normalized =
        roster_hello::check_binding(&bindings, 1, &parsed.identity_pub).expect("first binding");
    bindings.insert(1, normalized);

    // A second identity claims the same slot.
    let hello = sealed_hello(
        roster_hello::PURPOSE_BOOTSTRAP,
        &ceremony,
        &room,
        1,
        &second,
    );
    let (_, parsed) = accepted(
        &room,
        1,
        &hello,
        &second,
        roster_hello::PURPOSE_BOOTSTRAP,
        &ceremony,
        3,
    )
    .expect("the hello itself is valid");
    assert!(
        roster_hello::check_binding(&bindings, 1, &parsed.identity_pub).is_err(),
        "a slot must not be bound to two identities"
    );
}

#[test]
fn one_identity_in_two_slots_is_rejected() {
    let room = "ef".repeat(16);
    let ceremony = roster_hello::bootstrap_ceremony_id(&room, 3, 2);
    let id = Identity::generate();

    let mut bindings: BTreeMap<u16, String> = BTreeMap::new();
    let hello = sealed_hello(roster_hello::PURPOSE_BOOTSTRAP, &ceremony, &room, 1, &id);
    let (_, parsed) = accepted(
        &room,
        1,
        &hello,
        &id,
        roster_hello::PURPOSE_BOOTSTRAP,
        &ceremony,
        3,
    )
    .expect("slot 1 hello");
    let normalized =
        roster_hello::check_binding(&bindings, 1, &parsed.identity_pub).expect("binding");
    bindings.insert(1, normalized);

    // The same device also tries to claim slot 2.
    let hello = sealed_hello(roster_hello::PURPOSE_BOOTSTRAP, &ceremony, &room, 2, &id);
    let (_, parsed) = accepted(
        &room,
        2,
        &hello,
        &id,
        roster_hello::PURPOSE_BOOTSTRAP,
        &ceremony,
        3,
    )
    .expect("the hello itself is valid");
    assert!(
        roster_hello::check_binding(&bindings, 2, &parsed.identity_pub).is_err(),
        "one identity must not hold two slots"
    );
}

#[test]
fn hello_from_another_room_or_ceremony_is_rejected() {
    let room = "aa".repeat(16);
    let other_room = "bb".repeat(16);
    let ceremony = roster_hello::bootstrap_ceremony_id(&room, 3, 2);
    let id = Identity::generate();
    let slot = 2;

    // Different room inside the payload (even with a fresh signature).
    let mut hello = RosterHello::new(
        roster_hello::PURPOSE_BOOTSTRAP,
        &ceremony,
        &other_room,
        slot,
        &id,
        None,
        None,
    );
    hello.seal(&id);
    let msg = relay_msg(&room, slot, &hello, &id);
    assert!(
        RosterHello::from_message(
            &room,
            &msg,
            0,
            roster_hello::PURPOSE_BOOTSTRAP,
            &ceremony,
            3
        )
        .is_err(),
        "a hello bound to another room must be rejected"
    );

    // Different ceremony.
    let hello = sealed_hello(
        roster_hello::PURPOSE_BOOTSTRAP,
        &roster_hello::bootstrap_ceremony_id(&room, 3, 3),
        &room,
        slot,
        &id,
    );
    let msg = relay_msg(&room, slot, &hello, &id);
    assert!(
        RosterHello::from_message(
            &room,
            &msg,
            0,
            roster_hello::PURPOSE_BOOTSTRAP,
            &ceremony,
            3
        )
        .is_err(),
        "a hello from another ceremony must be rejected"
    );

    // Different purpose.
    let hello = sealed_hello(roster_hello::PURPOSE_ADOPT, &ceremony, &room, slot, &id);
    let msg = relay_msg(&room, slot, &hello, &id);
    assert!(
        RosterHello::from_message(
            &room,
            &msg,
            0,
            roster_hello::PURPOSE_BOOTSTRAP,
            &ceremony,
            3
        )
        .is_err(),
        "a hello for another roster operation must be rejected"
    );

    // Claiming a slot that the envelope did not come from.
    let hello = sealed_hello(roster_hello::PURPOSE_BOOTSTRAP, &ceremony, &room, 3, &id);
    let msg = relay_msg(&room, slot, &hello, &id);
    assert!(
        RosterHello::from_message(
            &room,
            &msg,
            0,
            roster_hello::PURPOSE_BOOTSTRAP,
            &ceremony,
            3
        )
        .is_err(),
        "slot must match the envelope sender"
    );
}

#[test]
fn adoption_checks_group_key_and_verifying_share() {
    let room = "bb".repeat(16);
    let group = "aa".repeat(32);
    let share = "bb".repeat(32);
    let ceremony = roster_hello::adopt_ceremony_id(&group);
    let id = Identity::generate();
    let mut hello = RosterHello::new(
        roster_hello::PURPOSE_ADOPT,
        &ceremony,
        &room,
        1,
        &id,
        Some(group.clone()),
        Some(share.clone()),
    );
    hello.seal(&id);

    assert!(
        roster_hello::check_adopt_hello(&hello, &group, Some(share.as_str())).is_ok()
    );
    assert!(
        roster_hello::check_adopt_hello(&hello, &"cc".repeat(32), Some(share.as_str())).is_err(),
        "a hello reporting another vault's group key must be rejected"
    );
    assert!(
        roster_hello::check_adopt_hello(&hello, &group, Some("dd".repeat(32).as_str())).is_err(),
        "a hello reporting another slot's verifying share must be rejected"
    );
    assert!(
        roster_hello::check_adopt_hello(&hello, &group, None).is_err(),
        "a slot outside the public package must be rejected"
    );

    let mut no_key = hello.clone();
    no_key.group_key_hex = None;
    assert!(
        roster_hello::check_adopt_hello(&no_key, &group, Some(share.as_str())).is_err()
    );
}

#[test]
fn adoption_merges_and_never_rebinds() {
    let mut existing: BTreeMap<u16, String> = BTreeMap::new();
    existing.insert(1, "aa".to_string());
    existing.insert(2, "bb".to_string());

    // A later run may add a previously missing slot.
    let mut seen: BTreeMap<u16, String> = BTreeMap::new();
    seen.insert(1, "aa".to_string());
    seen.insert(3, "cc".to_string());
    let merged = roster_hello::merge_bindings(&existing, &seen).expect("merge");
    assert_eq!(merged.len(), 3);
    assert_eq!(merged.get(&3), Some(&"cc".to_string()));
    assert_eq!(merged.get(&2), Some(&"bb".to_string()));

    // But it may never change an existing binding.
    let mut rebound: BTreeMap<u16, String> = BTreeMap::new();
    rebound.insert(1, "zz".to_string());
    assert!(
        roster_hello::merge_bindings(&existing, &rebound).is_err(),
        "an existing slot must never be rebound"
    );
}

#[test]
fn roster_summary_json_is_parseable() {
    let first = Identity::generate();
    let second = Identity::generate();
    let roster = Roster {
        v: ROSTER_VERSION,
        vault_id: "vault".to_string(),
        room_id: "ab".repeat(16),
        ceremony_id: "adopt:aa".to_string(),
        ak: "11".repeat(32),
        orchard_address: "22".repeat(43),
        threshold: 2,
        max_signers: 3,
        transcript_hash: "33".repeat(32),
        slots: vec![
            RosterSlot {
                slot: 1,
                identity_pub: first.public_hex(),
                verifying_share: "44".repeat(32),
            },
            RosterSlot {
                slot: 2,
                identity_pub: second.public_hex(),
                verifying_share: "55".repeat(32),
            },
        ],
    };

    let json = summary_json(&roster, &[1, 2]).expect("summary");
    let value: serde_json::Value = serde_json::from_str(&json).expect("valid JSON");
    assert_eq!(value["threshold"], 2);
    assert_eq!(value["maxSigners"], 3);
    assert_eq!(value["rosterHashHex"].as_str().unwrap().len(), 64);
    assert_eq!(value["adopted"], serde_json::json!([1, 2]));
    assert_eq!(value["missing"], serde_json::json!([3]));
    let slots = value["slots"].as_array().expect("slots array");
    assert_eq!(slots.len(), 2);
    assert_eq!(slots[0]["slot"], 1);
    assert_eq!(slots[0]["identityPubHex"], first.public_hex());
    assert_eq!(slots[0]["fingerprint"].as_str().unwrap().len(), 64);
    assert_eq!(slots[0]["verifyingShareHex"], "44".repeat(32));
}

#[test]
fn bootstrap_ceremony_id_is_deterministic_and_parameter_bound() {
    let a = roster_hello::bootstrap_ceremony_id("abab", 3, 2);
    assert_eq!(a, roster_hello::bootstrap_ceremony_id("abab", 3, 2));
    assert_ne!(a, roster_hello::bootstrap_ceremony_id("abab", 3, 3));
    assert_ne!(a, roster_hello::bootstrap_ceremony_id("abab", 4, 2));
    assert_ne!(a, roster_hello::bootstrap_ceremony_id("cdcd", 3, 2));
    assert_eq!(a.len(), 32);
}
