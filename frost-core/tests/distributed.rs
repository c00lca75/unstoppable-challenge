//! Route G integration tests: authenticated DKG over a real TCP relay, refusal
//! of blind-signing requests, and relay slot hygiene.
#![cfg(feature = "wallet")]

use std::io::{BufRead, BufReader, Write};
use std::net::TcpStream;
use std::sync::Arc;

use frost_core_prototype::distributed::{
    distributed_room_id, distributed_sign_participate, dkg_run_authenticated,
    dkg_run_authenticated_bootstrap, roster_adopt, roster_state,
};
use frost_core_prototype::identity::{identity_generate, identity_public_hex, IdentityHandle};
use frost_core_prototype::roster::{Invite, Roster, RosterSlot, INVITE_VERSION};
use frost_core_prototype::uniffi_api::{run_dkg, Share};

fn start_relay() -> String {
    let server = frost_core_prototype::relay::RelayServer::bind("127.0.0.1:0").expect("bind");
    let addr = server.local_addr().expect("addr");
    std::thread::spawn(move || server.run());
    addr.to_string()
}

fn now_unix() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

/// Build one signed invite per slot, all bound to the same room/ceremony/roster.
fn invites(
    passphrase: &str,
    pubs: &[String],
    max_signers: u16,
    threshold: u16,
    inviter: &IdentityHandle,
) -> Vec<String> {
    let room = distributed_room_id(passphrase.to_string()).expect("room id");
    let slots: Vec<RosterSlot> = (1..=max_signers)
        .map(|slot| RosterSlot {
            slot,
            identity_pub: pubs[(slot - 1) as usize].clone(),
            verifying_share: String::new(),
        })
        .collect();
    (1..=max_signers)
        .map(|slot| {
            let mut invite = Invite {
                v: INVITE_VERSION,
                vault_id: "vault-integration".to_string(),
                room_id: room.clone(),
                ceremony_id: "ef".repeat(16),
                slot,
                identity_pub: pubs[(slot - 1) as usize].clone(),
                inviter_slot: 1,
                inviter_identity_pub: String::new(),
                threshold,
                max_signers,
                expires_at_unix: now_unix() + 600,
                roster: slots.clone(),
                sig: String::new(),
            };
            invite.seal(inviter.inner());
            invite.to_json().expect("invite json")
        })
        .collect()
}

#[test]
fn authenticated_dkg_runs_over_a_real_relay() {
    let url = start_relay();
    let pass = "authenticated-dkg-passphrase".to_string();
    let max_signers = 3u16;
    let threshold = 2u16;

    let identities: Vec<Arc<IdentityHandle>> =
        (0..max_signers).map(|_| identity_generate()).collect();
    let pubs: Vec<String> = identities
        .iter()
        .map(|i| identity_public_hex(i.clone()))
        .collect();
    let invites = invites(&pass, &pubs, max_signers, threshold, &identities[0]);
    let dirs: Vec<tempfile::TempDir> = (0..max_signers)
        .map(|_| tempfile::tempdir().expect("tempdir"))
        .collect();

    let mut handles = Vec::new();
    for slot in 0..max_signers as usize {
        let url = url.clone();
        let pass = pass.clone();
        let identity = identities[slot].clone();
        let invite = invites[slot].clone();
        let state = dirs[slot].path().to_string_lossy().to_string();
        handles.push(std::thread::spawn(move || {
            dkg_run_authenticated(
                (slot as u16) + 1,
                pass,
                url,
                max_signers,
                threshold,
                identity,
                invite,
                40,
                state,
            )
        }));
    }

    let shares: Vec<Arc<Share>> = handles
        .into_iter()
        .map(|h| h.join().expect("join").expect("authenticated dkg"))
        .collect();

    let aks: Vec<String> = shares.iter().map(|s| s.group_key_hex()).collect();
    assert!(
        aks.windows(2).all(|w| w[0] == w[1]),
        "every participant must derive the same group key"
    );

    let room = distributed_room_id(pass.clone()).expect("room id");
    let mut rosters = Vec::new();
    for dir in &dirs {
        let roster = Roster::load(dir.path(), &room).expect("roster persisted");
        assert_eq!(roster.max_signers, max_signers);
        assert_eq!(roster.threshold, threshold);
        assert_eq!(roster.slots.len(), max_signers as usize);
        assert_eq!(roster.transcript_hash.len(), 64);
        assert_eq!(roster.ak, aks[0]);
        assert!(!roster.orchard_address.is_empty());
        for slot in &roster.slots {
            assert!(
                !slot.verifying_share.is_empty(),
                "the roster must record every verifying share"
            );
            assert_eq!(slot.identity_pub.len(), 64);
        }
        rosters.push(roster);
    }
    // Same transcript and roster digest on every device.
    let hash = rosters[0].hash();
    assert!(
        rosters.iter().all(|r| r.hash() == hash),
        "every participant must end with the same roster digest"
    );
    assert!(
        rosters
            .iter()
            .all(|r| r.transcript_hash == rosters[0].transcript_hash),
        "every participant must end with the same transcript digest"
    );
}

#[test]
fn authenticated_three_of_five_dkg() {
    let url = start_relay();
    let pass = "authenticated-3-of-5".to_string();
    let max_signers = 5u16;
    let threshold = 3u16;

    let identities: Vec<Arc<IdentityHandle>> =
        (0..max_signers).map(|_| identity_generate()).collect();
    let pubs: Vec<String> = identities
        .iter()
        .map(|i| identity_public_hex(i.clone()))
        .collect();
    let invites = invites(&pass, &pubs, max_signers, threshold, &identities[0]);
    let dirs: Vec<tempfile::TempDir> = (0..max_signers)
        .map(|_| tempfile::tempdir().expect("tempdir"))
        .collect();

    let mut handles = Vec::new();
    for slot in 0..max_signers as usize {
        let url = url.clone();
        let pass = pass.clone();
        let identity = identities[slot].clone();
        let invite = invites[slot].clone();
        let state = dirs[slot].path().to_string_lossy().to_string();
        handles.push(std::thread::spawn(move || {
            dkg_run_authenticated(
                (slot as u16) + 1,
                pass,
                url,
                max_signers,
                threshold,
                identity,
                invite,
                40,
                state,
            )
        }));
    }

    let shares: Vec<Arc<Share>> = handles
        .into_iter()
        .map(|h| h.join().expect("join").expect("3-of-5 dkg"))
        .collect();
    let aks: Vec<String> = shares.iter().map(|s| s.group_key_hex()).collect();
    assert!(aks.windows(2).all(|w| w[0] == w[1]));
}

#[test]
fn legacy_blind_signing_request_is_refused() {
    let url = start_relay();
    let pass = "refuse-blind-signing".to_string();
    let room = distributed_room_id(pass.clone()).expect("room id");

    // A peer that joins slot 1 and publishes the old request shape (message and
    // alpha only, no PCZT).
    let mut coordinator = TcpStream::connect(&url).expect("connect");
    writeln!(
        coordinator,
        "{}",
        serde_json::json!({ "op": "join", "room": room, "participant": 1 })
    )
    .expect("join");
    let mut reader = BufReader::new(coordinator.try_clone().expect("clone"));
    let mut line = String::new();
    reader.read_line(&mut line).expect("hello");
    assert!(line.contains("hello"), "relay must greet the peer: {line}");

    // The signer joins after the handshake and starts waiting.
    let shares = run_dkg(vec![1, 2, 3]).expect("local dkg for a share");
    let share = shares[1].clone();
    let url2 = url.clone();
    let pass2 = pass.clone();
    let signer =
        std::thread::spawn(move || distributed_sign_participate(2, pass2, url2, share, 10));
    std::thread::sleep(std::time::Duration::from_millis(400));

    // Old-style request: no PCZT, so nothing can be inspected.
    let payload = serde_json::json!({
        "message": "11".repeat(32),
        "alpha": "00".repeat(32),
        "initiator": 1,
    })
    .to_string();
    writeln!(
        coordinator,
        "{}",
        serde_json::json!({
            "op": "send",
            "kind": "sreq",
            "to": serde_json::Value::Null,
            "id": "aa".repeat(16),
            "payload": payload,
        })
    )
    .expect("send request");

    let result = signer.join().expect("join");
    assert!(
        result.is_err(),
        "a signing request without a PCZT must be refused, got {result:?}"
    );
}

#[test]
fn relay_rejects_a_second_connection_for_the_same_slot() {
    let url = start_relay();
    let room = "ab".repeat(16);

    let mut first = TcpStream::connect(&url).expect("connect first");
    writeln!(
        first,
        "{}",
        serde_json::json!({ "op": "join", "room": room, "participant": 1 })
    )
    .expect("join first");
    let mut reader = BufReader::new(first.try_clone().expect("clone"));
    let mut line = String::new();
    reader.read_line(&mut line).expect("hello");
    assert!(line.contains("hello"));

    let mut second = TcpStream::connect(&url).expect("connect second");
    writeln!(
        second,
        "{}",
        serde_json::json!({ "op": "join", "room": room, "participant": 1 })
    )
    .expect("join second");
    let mut reader2 = BufReader::new(second.try_clone().expect("clone"));
    let mut line2 = String::new();
    reader2.read_line(&mut line2).expect("error");
    assert!(
        line2.contains("error"),
        "the relay must refuse a shadowed participant slot, got {line2}"
    );

    // Keep the first connection alive until the end of the test.
    drop(first);
}

#[test]
fn bootstrap_roster_then_authenticated_dkg() {
    let url = start_relay();
    let pass = "bootstrap-roster-passphrase".to_string();
    let max_signers = 3u16;
    let threshold = 2u16;

    let identities: Vec<Arc<IdentityHandle>> =
        (0..max_signers).map(|_| identity_generate()).collect();
    let pubs: Vec<String> = identities
        .iter()
        .map(|i| identity_public_hex(i.clone()))
        .collect();
    let dirs: Vec<tempfile::TempDir> = (0..max_signers)
        .map(|_| tempfile::tempdir().expect("tempdir"))
        .collect();

    let started = std::time::Instant::now();
    let mut handles = Vec::new();
    for slot in 0..max_signers as usize {
        let url = url.clone();
        let pass = pass.clone();
        let identity = identities[slot].clone();
        let state = dirs[slot].path().to_string_lossy().to_string();
        handles.push(std::thread::spawn(move || {
            dkg_run_authenticated_bootstrap(
                (slot as u16) + 1,
                pass,
                url,
                max_signers,
                threshold,
                identity,
                state,
                40,
            )
        }));
    }

    let shares: Vec<Arc<Share>> = handles
        .into_iter()
        .map(|h| h.join().expect("join").expect("bootstrap dkg"))
        .collect();
    // The roster exchange ends once every other slot has answered. It used to
    // wait for its own hello as well, i.e. always the full 40 s timeout.
    assert!(
        started.elapsed() < std::time::Duration::from_secs(30),
        "bootstrap ran to its timeout: {:?}",
        started.elapsed()
    );
    let aks: Vec<String> = shares.iter().map(|s| s.group_key_hex()).collect();
    assert!(aks.windows(2).all(|w| w[0] == w[1]));

    let room = distributed_room_id(pass.clone()).expect("room id");
    for dir in &dirs {
        let roster = Roster::load(dir.path(), &room).expect("roster persisted");
        assert_eq!(roster.slots.len(), max_signers as usize);
        assert_eq!(roster.threshold, threshold);
        assert_eq!(roster.max_signers, max_signers);
        assert_eq!(roster.transcript_hash.len(), 64);
        assert_eq!(roster.ak, aks[0]);
        for slot in &roster.slots {
            assert_eq!(
                slot.identity_pub,
                pubs[(slot.slot - 1) as usize],
                "slot {} must be bound to the identity that bootstrapped it",
                slot.slot
            );
            assert!(!slot.verifying_share.is_empty());
        }
    }

    // The UI summary is available immediately after bootstrap.
    let summary = roster_state(dirs[0].path().to_string_lossy().to_string(), pass.clone())
        .expect("roster state");
    let value: serde_json::Value = serde_json::from_str(&summary).expect("summary JSON");
    assert_eq!(value["maxSigners"], max_signers);
    assert_eq!(value["missing"], serde_json::json!([]));
}

#[test]
fn roster_adoption_over_relay_accepts_quorum_and_adds_slots() {
    let url = start_relay();
    let pass = "adopt-roster-passphrase".to_string();
    let shares = run_dkg(vec![1, 2, 3]).expect("in-process legacy vault");
    let identities: Vec<Arc<IdentityHandle>> = (0..3).map(|_| identity_generate()).collect();
    let dirs: Vec<tempfile::TempDir> = (0..3).map(|_| tempfile::tempdir().unwrap()).collect();
    let room = distributed_room_id(pass.clone()).expect("room id");

    // Run 1: a quorum (slots 1 and 2) adopts the funded legacy vault.
    let mut handles = Vec::new();
    for idx in [0usize, 1] {
        let url = url.clone();
        let pass = pass.clone();
        let share = shares[idx].clone();
        let identity = identities[idx].clone();
        let state = dirs[idx].path().to_string_lossy().to_string();
        handles.push(std::thread::spawn(move || {
            roster_adopt((idx as u16) + 1, pass, url, share, identity, state, 20)
        }));
    }
    let summaries: Vec<String> = handles
        .into_iter()
        .map(|h| h.join().expect("join").expect("adopt"))
        .collect();
    for summary in &summaries {
        let value: serde_json::Value = serde_json::from_str(summary).expect("summary JSON");
        assert_eq!(value["threshold"], 2);
        assert_eq!(value["maxSigners"], 3);
        assert_eq!(value["slots"].as_array().unwrap().len(), 2);
        assert_eq!(value["missing"], serde_json::json!([3]));
    }

    let first_bindings: Vec<String> = {
        let roster = Roster::load(dirs[0].path(), &room).expect("roster");
        roster
            .slots
            .iter()
            .map(|s| s.identity_pub.clone())
            .collect()
    };
    assert_eq!(first_bindings.len(), 2);

    // Run 2: all three devices run adoption again; the missing slot is added and
    // the existing bindings are unchanged.
    let mut handles = Vec::new();
    for idx in 0..3usize {
        let url = url.clone();
        let pass = pass.clone();
        let share = shares[idx].clone();
        let identity = identities[idx].clone();
        let state = dirs[idx].path().to_string_lossy().to_string();
        handles.push(std::thread::spawn(move || {
            roster_adopt((idx as u16) + 1, pass, url, share, identity, state, 20)
        }));
    }
    let summaries: Vec<String> = handles
        .into_iter()
        .map(|h| h.join().expect("join").expect("adopt again"))
        .collect();
    for summary in &summaries {
        let value: serde_json::Value = serde_json::from_str(summary).expect("summary JSON");
        assert_eq!(value["slots"].as_array().unwrap().len(), 3);
        assert_eq!(value["missing"], serde_json::json!([]));
    }

    let roster = Roster::load(dirs[0].path(), &room).expect("roster after run 2");
    assert_eq!(roster.slots.len(), 3);
    for binding in &first_bindings {
        assert!(
            roster.slots.iter().any(|s| &s.identity_pub == binding),
            "an existing binding must never change"
        );
    }
    let summary =
        roster_state(dirs[0].path().to_string_lossy().to_string(), pass).expect("roster state");
    let value: serde_json::Value = serde_json::from_str(&summary).expect("summary JSON");
    assert_eq!(value["slots"].as_array().unwrap().len(), 3);
    assert_eq!(value["adopted"], serde_json::json!([]));
}

#[test]
fn roster_state_is_empty_without_a_roster() {
    let dir = tempfile::tempdir().unwrap();
    let summary = roster_state(
        dir.path().to_string_lossy().to_string(),
        "no-roster-here".to_string(),
    )
    .expect("state");
    assert!(summary.is_empty());
}

#[test]
fn legacy_dummy_pczt_request_is_refused() {
    let url = start_relay();
    let pass = "refuse-dummy-pczt".to_string();
    let room = distributed_room_id(pass.clone()).expect("room id");

    let mut coordinator = TcpStream::connect(&url).expect("connect");
    writeln!(
        coordinator,
        "{}",
        serde_json::json!({ "op": "join", "room": room, "participant": 1 })
    )
    .expect("join");
    let mut reader = BufReader::new(coordinator.try_clone().expect("clone"));
    let mut line = String::new();
    reader.read_line(&mut line).expect("hello");
    assert!(line.contains("hello"));

    let shares = run_dkg(vec![1, 2, 3]).expect("local dkg for a share");
    let share = shares[1].clone();
    let url2 = url.clone();
    let pass2 = pass.clone();
    let signer =
        std::thread::spawn(move || distributed_sign_participate(2, pass2, url2, share, 10));
    std::thread::sleep(std::time::Duration::from_millis(400));

    // A dummy PCZT field must not be enough to authorise an arbitrary message.
    let payload = serde_json::json!({
        "pczt": "00",
        "message": "11".repeat(32),
        "alpha": "00".repeat(32),
        "initiator": 1,
    })
    .to_string();
    writeln!(
        coordinator,
        "{}",
        serde_json::json!({
            "op": "send",
            "kind": "sreq",
            "to": serde_json::Value::Null,
            "id": "cc".repeat(16),
            "payload": payload,
        })
    )
    .expect("send request");

    let result = signer.join().expect("join");
    assert!(
        result.is_err(),
        "a dummy PCZT must never be signed, got {result:?}"
    );
}
