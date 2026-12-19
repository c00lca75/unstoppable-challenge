//! Device identity, envelope, invite and roster tests (security foundation).
//!
//! These cover: domain separation, persistence, envelope binding to
//! room/kind/id/to/from/payload, invite binding to vault/room/ceremony/slot/
//! identity/expiry, roster uniqueness, and roster-digest stability.

use frost_core_prototype::identity::{
    identity_fingerprint, identity_generate, identity_generate_in, identity_load,
    identity_public_hex, identity_sign, identity_sign_domain, identity_verify,
    identity_verify_domain, Envelope, Identity,
};
use frost_core_prototype::roster::{
    validate_roster_slots, Invite, Roster, RosterSlot, INVITE_VERSION, ROSTER_VERSION,
};

fn roster_of(ids: &[String]) -> Vec<RosterSlot> {
    ids.iter()
        .enumerate()
        .map(|(i, pubkey)| RosterSlot {
            slot: (i as u16) + 1,
            identity_pub: pubkey.clone(),
            verifying_share: String::new(),
        })
        .collect()
}

fn identity_pubs(n: usize) -> (Vec<Identity>, Vec<String>) {
    let ids: Vec<Identity> = (0..n).map(|_| Identity::generate()).collect();
    let pubs = ids.iter().map(|i| i.public_hex()).collect();
    (ids, pubs)
}

fn far_future() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
        + 600
}

fn sample_invite(ids: &[Identity], pubs: &[String]) -> Invite {
    let mut invite = Invite {
        v: INVITE_VERSION,
        vault_id: "vault-test".into(),
        room_id: "ab".repeat(16),
        ceremony_id: "cd".repeat(16),
        slot: 2,
        identity_pub: pubs[1].clone(),
        inviter_slot: 1,
        inviter_identity_pub: String::new(),
        threshold: 2,
        max_signers: 3,
        expires_at_unix: far_future(),
        roster: roster_of(pubs),
        sig: String::new(),
    };
    invite.seal(&ids[0]);
    invite
}

#[test]
fn identity_sign_verify_and_fingerprint() {
    let handle = identity_generate();
    let public = identity_public_hex(handle.clone());
    let message = "00112233".to_string();

    let sig = identity_sign(handle.clone(), message.clone()).expect("sign");
    assert!(identity_verify(public.clone(), message.clone(), sig.clone()).expect("verify"));

    // A different message must not verify.
    assert!(!identity_verify(public.clone(), "00112234".to_string(), sig.clone()).unwrap());

    // A different key must not verify.
    let other = identity_generate();
    let other_public = identity_public_hex(other.clone());
    assert!(!identity_verify(other_public, message.clone(), sig.clone()).unwrap());

    // Fingerprint is stable and key-dependent.
    let fp = identity_fingerprint(handle.clone());
    let other_fp = identity_fingerprint(other);
    assert_eq!(fp.len(), 64);
    assert_eq!(
        fp,
        identity_fingerprint(handle),
        "fingerprint must be stable"
    );
    assert_ne!(fp, other_fp);
}

#[test]
fn identity_domains_are_separated() {
    let handle = identity_generate();
    let public = identity_public_hex(handle.clone());
    let message = "deadbeef".to_string();

    let plain = identity_sign(handle.clone(), message.clone()).unwrap();
    let domain = identity_sign_domain(handle, "zkf-test-domain".into(), message.clone()).unwrap();

    // A signature for one domain must not verify in another.
    assert!(identity_verify_domain(
        public.clone(),
        "zkf-test-domain".into(),
        message.clone(),
        domain.clone()
    )
    .unwrap());
    assert!(!identity_verify_domain(
        public.clone(),
        "zkf-test-domain".into(),
        message.clone(),
        plain.clone()
    )
    .unwrap());
    assert!(!identity_verify(public, message, domain).unwrap());
}

#[test]
fn identity_persists_and_refuses_replacement() {
    let dir = tempfile::tempdir().unwrap();
    let state = dir.path().to_string_lossy().to_string();

    let created = identity_generate_in(state.clone()).expect("generate");
    let public = identity_public_hex(created.clone());

    let loaded = identity_load(state.clone()).expect("load");
    assert_eq!(
        identity_public_hex(loaded),
        public,
        "identity must round-trip"
    );

    // The key file must not be group/world readable.
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let path = dir.path().join("device_identity.json");
        let mode = std::fs::metadata(&path).unwrap().permissions().mode() & 0o777;
        assert_eq!(mode, 0o600, "identity file must be 0600");
    }

    // Generating again must not silently replace the device identity.
    assert!(identity_generate_in(state).is_err());
}

#[test]
fn envelope_binds_sender_room_and_payload() {
    let me = Identity::generate();
    let env = Envelope::new(
        "room-1".to_string(),
        "sreq".to_string(),
        Some("id-1".to_string()),
        None,
        2,
        "payload".to_string(),
    )
    .sign(&me);

    assert_eq!(env.verify().expect("valid envelope"), me.public_bytes());

    // Changing any signed field must break the signature.
    let mut tampered = env.clone();
    tampered.from = 3;
    assert!(tampered.verify().is_err(), "from must be covered");

    let mut tampered = env.clone();
    tampered.payload = "payload2".to_string();
    assert!(tampered.verify().is_err(), "payload must be covered");

    let mut tampered = env.clone();
    tampered.to = Some(1);
    assert!(tampered.verify().is_err(), "to must be covered");

    let mut tampered = env.clone();
    tampered.kind = "spkg".to_string();
    assert!(tampered.verify().is_err(), "kind must be covered");

    let mut tampered = env.clone();
    tampered.room = "room-2".to_string();
    assert!(tampered.verify().is_err(), "room must be covered");

    let mut unsigned = env;
    unsigned.sig = None;
    assert!(
        unsigned.verify().is_err(),
        "unsigned envelope must be refused"
    );
}

#[test]
fn invite_is_bound_to_slot_identity_room_and_expiry() {
    let (ids, pubs) = identity_pubs(3);
    let invite = sample_invite(&ids, &pubs);

    let room = invite.room_id.clone();
    invite
        .validate_for(2, &room, &pubs[1])
        .expect("valid invite for slot 2");

    // Wrong slot, wrong identity, wrong room.
    assert!(invite.validate_for(1, &room, &pubs[0]).is_err());
    assert!(invite.validate_for(2, &room, &pubs[2]).is_err());
    assert!(invite.validate_for(2, &"ff".repeat(16), &pubs[1]).is_err());

    // Expired.
    let mut expired = invite.clone();
    expired.expires_at_unix = 1;
    expired.seal(&ids[0]);
    assert!(expired.validate_for(2, &room, &pubs[1]).is_err());

    // Roster tampering invalidates the inviter's signature.
    let mut tampered = invite.clone();
    tampered.roster[2].identity_pub = pubs[0].clone();
    assert!(tampered.validate_for(2, &room, &pubs[1]).is_err());

    // Slot/identity swap inside the invite breaks the signature too.
    let mut tampered = invite.clone();
    tampered.slot = 3;
    tampered.identity_pub = pubs[2].clone();
    assert!(tampered.verify_signature().is_err());

    // A forged inviter key does not help.
    let mut forged = invite;
    forged.inviter_identity_pub = pubs[2].clone();
    assert!(forged.verify_signature().is_err());
}

#[test]
fn roster_rejects_duplicate_slot_and_duplicate_identity() {
    let (_, pubs) = identity_pubs(3);

    let mut slots = roster_of(&pubs);
    assert!(validate_roster_slots(&slots, 3).is_ok());

    let mut dup_slot = slots.clone();
    dup_slot[2].slot = 2;
    assert!(validate_roster_slots(&dup_slot, 3).is_err());

    let mut dup_identity = slots.clone();
    dup_identity[2].identity_pub = pubs[0].clone();
    assert!(
        validate_roster_slots(&dup_identity, 3).is_err(),
        "one device identity must not hold two slots"
    );

    let mut missing = slots.clone();
    missing.pop();
    assert!(validate_roster_slots(&missing, 3).is_err());

    // Case-insensitive hex must not let the same key slip in twice.
    slots[2].identity_pub = pubs[0].to_uppercase();
    assert!(validate_roster_slots(&slots, 3).is_err());
}

#[test]
fn roster_digest_is_order_independent_and_roster_bound() {
    let (_, pubs) = identity_pubs(3);
    let slots = roster_of(&pubs);
    let roster = Roster {
        v: ROSTER_VERSION,
        vault_id: "v".into(),
        room_id: "ab".repeat(16),
        ceremony_id: "cd".repeat(16),
        ak: "11".repeat(32),
        orchard_address: "22".repeat(43),
        threshold: 2,
        max_signers: 3,
        transcript_hash: "33".repeat(32),
        slots: slots.clone(),
    };
    let base = roster.hash();

    let mut reordered = roster.clone();
    reordered.slots.reverse();
    assert_eq!(reordered.hash(), base, "slot order must not matter");

    let mut changed = roster.clone();
    changed.slots[1].identity_pub = identity_public_hex(identity_generate());
    assert_ne!(
        changed.hash(),
        base,
        "identity change must change the digest"
    );

    let mut changed = roster.clone();
    changed.threshold = 3;
    assert_ne!(changed.hash(), base);

    let mut changed = roster;
    changed.orchard_address = "44".repeat(43);
    assert_ne!(changed.hash(), base);
}
