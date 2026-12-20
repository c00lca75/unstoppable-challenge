//! Signer-side transaction review: canonical intent, hashing, refusal rules.
//!
//! The positive end-to-end path needs a PCZT built for a vault key we control;
//! when the wallet fixture is present (`test-pczt.bin`) the inspector is also
//! exercised against real transaction bytes, with `ak` derived from the spend
//! itself (`rk − alpha·G`).

use frost_core_prototype::intent::{self, TransactionIntent, TxOutput, TxSpend, INTENT_VERSION};
use frost_core_prototype::pczt::parse_orchard_spends_extract_only;

fn out(recipient_byte: u8, value: u64, is_change: bool, memo_known: bool) -> TxOutput {
    let mut memo = vec![0u8; 512];
    if memo_known {
        memo[..5].copy_from_slice(b"hello");
    }
    TxOutput {
        pool: "orchard".to_string(),
        action_index: 0,
        recipient: [recipient_byte; 43],
        value_zat: value,
        memo,
        memo_known,
        is_change,
        user_address: None,
    }
}

fn base_intent() -> TransactionIntent {
    TransactionIntent {
        vault_ak: [7u8; 32],
        coin_type: 1,
        consensus_branch_id: 0x37a5_165b,
        tx_version: 6,
        sighash: [9u8; 32],
        outputs: vec![out(1, 10_000, false, true), out(2, 5_000, true, true)],
        fee_zat: 1_000,
        unknown_outputs: Vec::new(),
    }
}

#[test]
fn intent_hash_is_deterministic() {
    let a = base_intent();
    let b = base_intent();
    assert_eq!(a.canonical_bytes(), b.canonical_bytes());
    assert_eq!(a.hash(), b.hash());
    assert_eq!(a.canonical_bytes()[0], INTENT_VERSION);
    assert_ne!(a.hash(), [0u8; 32]);
    assert_eq!(a.hash_hex().len(), 64);
}

#[test]
fn intent_hash_covers_every_approval_relevant_field() {
    let base = base_intent().hash();

    let mut changed = base_intent();
    changed.outputs[0].value_zat += 1;
    assert_ne!(changed.hash(), base, "amount must be in the intent");

    let mut changed = base_intent();
    changed.outputs[0].recipient[0] ^= 1;
    assert_ne!(changed.hash(), base, "recipient must be in the intent");

    let mut changed = base_intent();
    changed.outputs[0].memo[0] = b'x';
    assert_ne!(changed.hash(), base, "memo bytes must be in the intent");

    let mut changed = base_intent();
    changed.outputs[0].memo_known = false;
    assert_ne!(changed.hash(), base, "memo knowledge must be in the intent");

    let mut changed = base_intent();
    changed.outputs[1].is_change = false;
    assert_ne!(changed.hash(), base, "change flag must be in the intent");

    let mut changed = base_intent();
    changed.fee_zat += 1;
    assert_ne!(changed.hash(), base, "fee must be in the intent");

    let mut changed = base_intent();
    changed.sighash[0] ^= 1;
    assert_ne!(changed.hash(), base, "sighash must be in the intent");

    let mut changed = base_intent();
    changed.vault_ak[0] ^= 1;
    assert_ne!(changed.hash(), base, "vault ak must be in the intent");

    let mut changed = base_intent();
    changed.coin_type = 133;
    assert_ne!(changed.hash(), base, "network must be in the intent");

    let mut changed = base_intent();
    changed.consensus_branch_id = 0x7719_0ad9;
    assert_ne!(changed.hash(), base, "branch id must be in the intent");

    let mut changed = base_intent();
    changed.tx_version = 5;
    assert_ne!(changed.hash(), base, "tx version must be in the intent");

    let mut changed = base_intent();
    changed
        .unknown_outputs
        .push("orchard action 9: value redacted".into());
    assert_ne!(
        changed.hash(),
        base,
        "unknown outputs must be in the intent"
    );

    // Structurally identical but a different output order is a different intent.
    let mut changed = base_intent();
    changed.outputs.reverse();
    assert_ne!(changed.hash(), base, "output order is part of the intent");
}

#[test]
fn unknown_output_blocks_signing() {
    let mut intent = base_intent();
    assert!(intent.is_signable());

    intent
        .unknown_outputs
        .push("orchard action 3: memo not recoverable".into());
    assert!(!intent.is_signable(), "unknown output must block signing");

    let text = intent::summary(&intent);
    assert!(text.contains("UNVERIFIED"), "summary must show the refusal");

    // A view with no outputs at all is not signable either.
    let empty = TransactionIntent {
        outputs: Vec::new(),
        ..base_intent()
    };
    assert!(!empty.is_signable());
}

#[test]
fn totals_and_single_payment() {
    let intent = base_intent();
    assert_eq!(intent.payment_total_zat(), 10_000);
    assert_eq!(intent.change_total_zat(), 5_000);
    let single = intent.single_payment().expect("one payment");
    assert_eq!(single.value_zat, 10_000);

    let mut two_payments = base_intent();
    two_payments.outputs[1].is_change = false;
    assert!(two_payments.single_payment().is_none());
    assert_eq!(two_payments.payment_total_zat(), 15_000);

    let summary = intent::summary(&intent);
    assert!(summary.contains("change to"));
    assert!(summary.contains("fee: 1000 zatoshi"));
}

#[test]
fn session_id_binds_intent_and_randomizer() {
    let intent = base_intent();
    let alpha_a = [3u8; 32];
    let alpha_b = [4u8; 32];
    assert_eq!(intent.session_id(&alpha_a), intent.session_id(&alpha_a));
    assert_ne!(intent.session_id(&alpha_a), intent.session_id(&alpha_b));

    let mut changed = base_intent();
    changed.fee_zat += 1;
    assert_ne!(
        intent.session_id(&alpha_a),
        changed.session_id(&alpha_a),
        "a changed intent must produce a different session id"
    );
}

#[test]
fn own_spends_require_one_shared_randomizer() {
    let intent = base_intent();
    let own = TxSpend {
        pool: "orchard".into(),
        action_index: 0,
        alpha: Some([5u8; 32]),
        rk: [6u8; 32],
        nullifier: [7u8; 32],
        value_zat: Some(11_000),
        ours: true,
    };
    assert_eq!(
        intent.single_own_spend_alpha(&[own.clone()]),
        Some([5u8; 32])
    );

    // A multi-note payment is signable in one session when every own spend uses
    // the same randomizer (the aggregated signature verifies under one `rk`).
    assert_eq!(
        intent.single_own_spend_alpha(&[own.clone(), own.clone()]),
        Some([5u8; 32]),
        "own spends sharing one alpha must be signable together"
    );

    // Different randomizers cannot share one FROST session.
    let other_alpha = TxSpend {
        alpha: Some([6u8; 32]),
        ..own.clone()
    };
    assert_eq!(
        intent.single_own_spend_alpha(&[own.clone(), other_alpha]),
        None,
        "own spends with different alphas must not be signed in one session"
    );

    // Foreign spends are ignored entirely.
    let foreign = TxSpend {
        ours: false,
        ..own.clone()
    };
    assert_eq!(intent.single_own_spend_alpha(&[foreign.clone()]), None);
    assert_eq!(
        intent.single_own_spend_alpha(&[own, foreign]),
        Some([5u8; 32])
    );
}

#[test]
fn foreign_vault_pczt_is_refused() {
    let path = std::env::var("ZKF_REAL_PCZT")
        .unwrap_or_else(|_| concat!(env!("CARGO_MANIFEST_DIR"), "/../test-pczt.bin").to_string());
    let Ok(bytes) = std::fs::read(&path) else {
        eprintln!("skip: no real PCZT at {path}");
        return;
    };

    // A key that did not authorise any spend in this PCZT must be refused.
    let ak = [0x11u8; 32];
    let err = intent::inspect_pczt(&bytes, ak, None);
    assert!(
        err.is_err(),
        "a PCZT whose spends belong to another vault must be refused"
    );
}

#[test]
fn real_pczt_is_inspected_without_trusting_the_coordinator() {
    let path = std::env::var("ZKF_REAL_PCZT")
        .unwrap_or_else(|_| concat!(env!("CARGO_MANIFEST_DIR"), "/../test-pczt.bin").to_string());
    let Ok(bytes) = std::fs::read(&path) else {
        eprintln!("skip: no real PCZT at {path}");
        return;
    };

    let parsed = parse_orchard_spends_extract_only(&bytes).expect("parse");
    let first = parsed.spends.first().expect("at least one spend");

    // The signer would know its own ak; here it is reconstructed from the spend
    // so the test can exercise the same code path on real transaction bytes.
    let ak = intent::ak_from_spend(&first.rk, &first.alpha).expect("ak");
    let review = intent::inspect_pczt(&bytes, ak, None).expect("inspect");

    assert!(review.spends.iter().any(|s| s.ours));
    assert_eq!(review.intent.sighash, parsed.sighash);
    assert!(
        !review.intent.outputs.is_empty() || !review.intent.unknown_outputs.is_empty(),
        "an inspected transaction must either list outputs or explain why it cannot"
    );
    assert_eq!(review.intent.vault_ak, ak);

    // Flipping the vault key must flip the result to a refusal.
    let mut wrong = ak;
    wrong[0] ^= 1;
    assert!(intent::inspect_pczt(&bytes, wrong, None).is_err());
}

#[test]
fn skeleton_pczt_cannot_be_signed() {
    let creator = ::pczt::roles::creator::Creator::new(0x37a5_165b, 100, 1, None, None)
        .expect("creator")
        .build()
        .expect("build");
    let bytes = creator.serialize().expect("serialize");
    // No Orchard spend is authorised by this (random) vault key.
    assert!(intent::inspect_pczt(&bytes, [0x42u8; 32], None).is_err());
}

#[test]
fn memo_text_follows_zip_302() {
    let mut o = out(1, 1, false, true);
    assert_eq!(o.memo_text(), "hello");

    // 0xF6 then zeros: "no memo", shown as nothing rather than mojibake.
    o.memo = vec![0u8; 512];
    o.memo[0] = 0xF6;
    assert_eq!(o.memo_text(), "");

    // Any other first byte above 0xF4 is not text: shown as bytes.
    o.memo[0] = 0xFF;
    o.memo[1] = 0xAB;
    assert_eq!(o.memo_text(), "binary memo, 2 bytes: ffab");
}
