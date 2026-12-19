//! Signing security: coordinator package mismatch, nonce one-shotness and the
//! persistent request/replay guard.

use std::sync::Arc;

use frost_core_prototype::intent;
use frost_core_prototype::pczt::parse_orchard_spends_extract_only;
use frost_core_prototype::request_guard::{RequestRecord, RequestStore, STATE_PEEKED};
use frost_core_prototype::uniffi_api::{run_dkg, Session, Share, Signer};

fn hex32(byte: u8) -> String {
    hex::encode([byte; 32])
}

fn setup() -> Vec<Arc<Share>> {
    run_dkg(vec![1, 2, 3]).expect("in-process dkg")
}

#[test]
fn coordinator_package_message_mismatch_is_refused() {
    let shares = setup();
    let share = shares[0].clone();
    let alpha = hex32(0);
    let approved = hex32(1); // the sighash the signer inspected
    let other = hex32(2); // what the coordinator actually put in the package

    let signer = Signer::new(share.clone());
    let commitment = signer.commit().expect("commit");
    // 2-of-3: a valid package needs two commitments.
    let co_signer = Signer::new(shares[1].clone());
    let co_commitment = co_signer.commit().expect("co-commit");
    // A package whose message is NOT the approved sighash.
    let session = Session::new(other.clone(), alpha.clone(), share.clone()).expect("session");
    let pkg = session
        .build_package_with_ids(vec![1, 2], vec![commitment, co_commitment])
        .expect("package");

    let refused = signer.sign_with_alpha_checked(pkg.clone(), alpha.clone(), approved.clone());
    assert!(
        refused.is_err(),
        "a signing package for another message must be refused"
    );

    // The one-shot nonces must NOT have been consumed by the refusal: the signer
    // can still sign a package it does accept (same nonces, no reuse).
    let ok = signer
        .sign_with_alpha_checked(pkg.clone(), alpha.clone(), other.clone())
        .expect("sign the package whose message is the expected sighash");
    assert_eq!(ok.len(), 32, "a FROST signature share is 32 bytes");

    // ...and exactly once.
    assert!(
        signer.sign_with_alpha_checked(pkg, alpha, other).is_err(),
        "nonces must never be used twice"
    );
}

#[test]
fn package_from_another_session_is_refused() {
    let shares = setup();
    let share = shares[0].clone();
    let alpha = hex32(0);
    let msg_a = hex32(0xaa);
    let msg_b = hex32(0xbb);

    let signer = Signer::new(share.clone());
    let commitment = signer.commit().expect("commit");
    let co_signer = Signer::new(shares[1].clone());
    let co_commitment = co_signer.commit().expect("co-commit");
    // Session B's package delivered to a signer that approved session A.
    // A 2-of-3 package needs two commitments, otherwise the refusal would come
    // from the Frost layer and the test would prove nothing.
    let session_b = Session::new(msg_b, alpha.clone(), share.clone()).expect("session b");
    let pkg_b = session_b
        .build_package_with_ids(vec![1, 2], vec![commitment, co_commitment])
        .expect("package b");

    assert!(
        signer
            .sign_with_alpha_checked(pkg_b, alpha.clone(), msg_a)
            .is_err(),
        "a package built for another session must be refused"
    );
}

#[test]
fn replay_of_a_request_is_refused_across_restart() {
    let dir = tempfile::tempdir().unwrap();
    let room = "ab".repeat(16);
    let record = RequestRecord::new(
        &room,
        &"01".repeat(16),
        &"02".repeat(32),
        &"03".repeat(32),
        &"04".repeat(32),
        &"05".repeat(32),
        2,
        1,
        vec![1, 2, 3, 4],
    );
    assert_eq!(record.state, STATE_PEEKED);

    {
        let store = RequestStore::new(dir.path(), &room).expect("store");
        store.claim(&record).expect("first claim");
        assert!(
            store.claim(&record).is_err(),
            "the same request id must not be inspected twice"
        );
    }

    // After a restart the record is still there.
    let store = RequestStore::new(dir.path(), &room).expect("store after restart");
    assert!(store.exists(&record.request_id));
    assert!(
        store.claim(&record).is_err(),
        "a restart must not permit a replayed request"
    );
}

#[test]
fn parallel_commits_cannot_both_win() {
    let dir = tempfile::tempdir().unwrap();
    let room = "cd".repeat(16);
    // Same package/session, two different request ids (a coordinator replaying
    // the same transaction under a fresh request id).
    let mut a = RequestRecord::new(
        &room,
        &"11".repeat(16),
        &"22".repeat(32),
        &"33".repeat(32),
        &"44".repeat(32),
        &"55".repeat(32),
        2,
        1,
        vec![9, 9],
    );
    let mut b = a.clone();
    b.request_id = "12".repeat(16);

    let mut store = RequestStore::new(dir.path(), &room).expect("store");
    store.claim(&a).expect("claim a");
    store.claim(&b).expect("claim b");

    store.mark_committed(&a).expect("commit a");
    assert!(
        store.mark_committed(&b).is_err(),
        "the same package must not be signed twice"
    );
    assert!(store.session_seen(&a.session_id));

    // Committing twice is refused as well.
    a.state = STATE_PEEKED.to_string();
    assert!(store.mark_committed(&a).is_err());
}

#[test]
fn rejected_request_does_not_burn_the_package() {
    let dir = tempfile::tempdir().unwrap();
    let room = "ef".repeat(16);
    let record = RequestRecord::new(
        &room,
        &"21".repeat(16),
        &"22".repeat(32),
        &"23".repeat(32),
        &"24".repeat(32),
        &"25".repeat(32),
        2,
        1,
        vec![7],
    );

    let mut store = RequestStore::new(dir.path(), &room).expect("store");
    store.claim(&record).expect("claim");
    store
        .mark_rejected(&record, "user declined")
        .expect("reject");
    assert!(
        !store.session_seen(&record.session_id),
        "a rejection must not burn the session"
    );
    assert!(
        store.mark_rejected(&record, "again").is_err(),
        "a request cannot be rejected twice"
    );
}

#[test]
fn request_store_rejects_unsafe_ids() {
    let dir = tempfile::tempdir().unwrap();
    assert!(RequestStore::new(dir.path(), "../../etc").is_err());
    assert!(RequestStore::new(dir.path(), "").is_err());

    let room = "aa".repeat(16);
    let mut store = RequestStore::new(dir.path(), &room).expect("store");
    let record = RequestRecord::new(
        &room,
        "../../escape",
        &"ab".repeat(32),
        &"ac".repeat(32),
        &"ad".repeat(32),
        &"ae".repeat(32),
        2,
        1,
        vec![],
    );
    assert!(store.claim(&record).is_err());
    assert!(store.load("../../etc/passwd").is_err());
    let _ = &mut store;
}

// ---------------------------------------------------------------------------
// Legacy (roster-less) request review
// ---------------------------------------------------------------------------

#[test]
fn legacy_request_with_dummy_or_empty_pczt_is_refused() {
    let ak = [7u8; 32];
    let message = hex32(1);
    let alpha = hex32(0);

    // Not a PCZT at all.
    assert!(intent::check_signing_request(&[0u8; 4], ak, &message, &alpha).is_err());
    assert!(intent::check_signing_request(&[], ak, &message, &alpha).is_err());

    // A well-formed but empty PCZT has no spend authorised by this vault.
    let creator = ::pczt::roles::creator::Creator::new(0x37a5_165b, 100, 1, None, None)
        .expect("creator")
        .build()
        .expect("build");
    let bytes = creator.serialize().expect("serialize");
    assert!(
        intent::check_signing_request(&bytes, ak, &message, &alpha).is_err(),
        "a dummy PCZT must never authorise a request"
    );
}

#[test]
fn legacy_request_must_match_the_pczt_it_carries() {
    let path = std::env::var("ZKF_REAL_PCZT")
        .unwrap_or_else(|_| concat!(env!("CARGO_MANIFEST_DIR"), "/../test-pczt.bin").to_string());
    let Ok(bytes) = std::fs::read(&path) else {
        eprintln!("skip: no real PCZT at {path}");
        return;
    };

    let parsed = parse_orchard_spends_extract_only(&bytes).expect("parse");
    let first = parsed.spends.first().expect("at least one spend");
    let ak = intent::ak_from_spend(&first.rk, &first.alpha).expect("ak");
    let review = intent::inspect_pczt(&bytes, ak, None).expect("inspect");
    let sighash = hex::encode(review.intent.sighash);
    let Some(alpha) = review.intent.single_own_spend_alpha(&review.spends) else {
        eprintln!("skip: fixture spends do not share one randomizer");
        return;
    };
    let alpha = hex::encode(alpha);

    if review.intent.is_signable() {
        // A request that provably matches the PCZT passes the review.
        assert!(intent::check_signing_request(&bytes, ak, &sighash, &alpha).is_ok());

        // A message the PCZT does not sighash is refused.
        assert!(intent::check_signing_request(&bytes, ak, &hex32(0x33), &alpha).is_err());

        // A randomizer the PCZT does not use is refused.
        assert!(intent::check_signing_request(&bytes, ak, &sighash, &hex32(0x44)).is_err());

        // Another vault key cannot claim this transaction.
        let mut wrong_ak = ak;
        wrong_ak[0] ^= 1;
        assert!(intent::check_signing_request(&bytes, wrong_ak, &sighash, &alpha).is_err());
    } else {
        // The fixture cannot be fully displayed (e.g. redacted memo); it must be
        // refused even when message and alpha happen to be correct.
        eprintln!(
            "fixture not fully inspectable: {}",
            review.intent.unknown_outputs.join("; ")
        );
        assert!(intent::check_signing_request(&bytes, ak, &sighash, &alpha).is_err());
    }
}

// ---------------------------------------------------------------------------
// Request store lifecycle: the stored PCZT is sensitive and short-lived
// ---------------------------------------------------------------------------

fn walk(dir: &std::path::Path) -> Vec<std::path::PathBuf> {
    let mut out = Vec::new();
    let mut stack = vec![dir.to_path_buf()];
    while let Some(current) = stack.pop() {
        for entry in std::fs::read_dir(&current).expect("read_dir") {
            let path = entry.expect("entry").path();
            if path.is_dir() {
                stack.push(path);
            } else {
                out.push(path);
            }
        }
    }
    out
}

fn now_unix() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

#[test]
fn commit_removes_the_stored_pczt() {
    let dir = tempfile::tempdir().unwrap();
    let room = "a1".repeat(16);
    let marker = vec![0xABu8; 64];
    let record = RequestRecord::new(
        &room,
        &"b2".repeat(16),
        &"c3".repeat(32),
        "d4",
        "e5",
        "f6",
        2,
        1,
        marker.clone(),
    );
    let mut store = RequestStore::new(dir.path(), &room).expect("store");
    store.claim(&record).expect("claim");
    store.mark_committed(&record).expect("commit");

    let loaded = store.load(&record.request_id).expect("load");
    assert!(
        loaded.pczt.is_empty(),
        "a committed request must not keep the PCZT"
    );
    assert!(loaded.burned, "a committed request must be marked burned");
    assert!(store.session_seen(&record.session_id));

    // Nothing under the state dir may still contain the hex-encoded payload.
    let needle = hex::encode(&marker);
    for path in walk(dir.path()) {
        let bytes = std::fs::read(&path).expect("read");
        assert!(
            !bytes
                .windows(needle.len())
                .any(|window| window == needle.as_bytes()),
            "PCZT bytes left on disk in {path:?}"
        );
    }
}

#[test]
fn reject_removes_the_pczt_but_keeps_the_request_id() {
    let dir = tempfile::tempdir().unwrap();
    let room = "a2".repeat(16);
    let record = RequestRecord::new(
        &room,
        &"b3".repeat(16),
        &"c4".repeat(32),
        "d5",
        "e6",
        "f7",
        2,
        1,
        vec![1, 2, 3, 4],
    );
    let mut store = RequestStore::new(dir.path(), &room).expect("store");
    store.claim(&record).expect("claim");
    store
        .mark_rejected(&record, "user declined")
        .expect("reject");

    let loaded = store.load(&record.request_id).expect("load");
    assert!(
        loaded.pczt.is_empty(),
        "a rejected request must drop the PCZT"
    );
    assert!(!store.session_seen(&record.session_id));
    assert!(
        store.claim(&record).is_err(),
        "a rejected request id must still block a replay"
    );
}

#[test]
fn old_request_payload_expires_but_replay_stays_blocked() {
    let dir = tempfile::tempdir().unwrap();
    let room = "a3".repeat(16);
    let record = RequestRecord::new(
        &room,
        &"b4".repeat(16),
        &"c5".repeat(32),
        "d6",
        "e7",
        "f8",
        2,
        1,
        vec![7, 7, 7],
    );
    let store = RequestStore::new(dir.path(), &room).expect("store");
    store.claim(&record).expect("claim");

    // Age the record by 25 h, as a restart a day later would see it.
    let path = dir
        .path()
        .join("rooms")
        .join(&room)
        .join("requests")
        .join(format!("{}.json", record.request_id));
    let mut value: serde_json::Value =
        serde_json::from_slice(&std::fs::read(&path).expect("read record")).expect("json");
    value["created_at_unix"] = serde_json::json!(now_unix() - 25 * 60 * 60);
    std::fs::write(&path, serde_json::to_vec(&value).expect("json")).expect("write record");

    let cleaned = store.sweep(now_unix()).expect("sweep");
    assert_eq!(cleaned, 1, "one expired payload must be dropped");
    assert!(
        store
            .load(&record.request_id)
            .expect("load")
            .pczt
            .is_empty(),
        "an expired payload must be gone"
    );
    assert!(
        store.claim(&record).is_err(),
        "expiring the payload must not unblock a replay"
    );

    // A fresh record is untouched.
    let fresh = RequestRecord::new(
        &room,
        &"d7".repeat(16),
        &"e8".repeat(32),
        "f9",
        "aa",
        "bb",
        2,
        1,
        vec![9, 9],
    );
    store.claim(&fresh).expect("claim fresh");
    assert_eq!(store.sweep(now_unix()).expect("sweep"), 0);
    assert_eq!(
        store.load(&fresh.request_id).expect("load").pczt,
        vec![9, 9],
        "a fresh payload must be preserved"
    );
}
