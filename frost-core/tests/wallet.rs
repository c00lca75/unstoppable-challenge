//! Route F integration tests for the wallet layer (share backups, local DB).
//!
//! Run with: `cargo test --features wallet --test wallet`
#![cfg(feature = "wallet")]

use frost_core_prototype::uniffi_api::run_dkg;
use frost_core_prototype::wallet_api::{
    apply_spend_signature, share_export, share_import, wallet_create_db, wallet_status,
};

#[test]
fn encrypted_share_backup_roundtrip() {
    let shares = run_dkg(vec![1, 2, 3]).expect("dkg");
    let original = &shares[0];
    let pass = "correct horse battery staple";

    let blob = share_export(original.clone(), pass.into()).expect("export");
    assert!(blob.starts_with(b"ZKFSHARE1"));
    // Ciphertext only: magic, salt, nonce, then AEAD output.
    assert!(blob.len() > 9 + 16 + 24 + 16);

    let restored = share_import(blob, pass.into()).expect("import");
    assert_eq!(restored.identifier(), original.identifier());
    assert_eq!(restored.group_key_hex(), original.group_key_hex());
    assert_eq!(
        restored.verifying_share_hex(),
        original.verifying_share_hex()
    );
}

#[test]
fn wrong_passphrase_is_rejected() {
    let shares = run_dkg(vec![1, 2, 3]).expect("dkg");
    let blob = share_export(shares[0].clone(), "pass-one".into()).expect("export");
    let err = share_import(blob, "pass-two".into());
    assert!(err.is_err(), "wrong passphrase must fail authentication");
}

#[test]
fn tampered_backup_is_rejected() {
    let shares = run_dkg(vec![1, 2, 3]).expect("dkg");
    let mut blob = share_export(shares[0].clone(), "pass".into()).expect("export");
    let last = blob.len() - 1;
    blob[last] ^= 0x01;
    assert!(share_import(blob, "pass".into()).is_err());
}

#[test]
fn two_restored_shares_can_sign() {
    // A backup must preserve signing capability, not just public metadata.
    let shares = run_dkg(vec![1, 2, 3]).expect("dkg");
    let s1 = share_import(
        share_export(shares[0].clone(), "p".into()).unwrap(),
        "p".into(),
    )
    .unwrap();
    let s2 = share_import(
        share_export(shares[1].clone(), "p".into()).unwrap(),
        "p".into(),
    )
    .unwrap();

    let alpha = "01".to_string() + &"00".repeat(31);
    let msg = "07".repeat(32);
    let session =
        frost_core_prototype::uniffi_api::Session::new(msg, alpha.clone(), s1.clone()).unwrap();
    let signer1 = frost_core_prototype::uniffi_api::Signer::new(s1.clone());
    let signer2 = frost_core_prototype::uniffi_api::Signer::new(s2.clone());
    let c1 = signer1.commit().unwrap();
    let c2 = signer2.commit().unwrap();
    let pkg = session.build_package(vec![c1, c2]).unwrap();
    let sh1 = signer1.sign_with_alpha(pkg.clone(), alpha.clone()).unwrap();
    let sh2 = signer2.sign_with_alpha(pkg.clone(), alpha.clone()).unwrap();
    assert!(signer1
        .verify_share(
            pkg.clone(),
            sh1.clone(),
            s1.verifying_share_hex(),
            alpha.clone()
        )
        .unwrap());
    assert!(signer2
        .verify_share(
            pkg.clone(),
            sh2.clone(),
            s2.verifying_share_hex(),
            alpha.clone()
        )
        .unwrap());
    let sig = session.aggregate(pkg, vec![sh1, sh2]).unwrap();
    let rk = session.randomized_group_key_hex();
    assert!(session.verify_final(sig, rk).unwrap());
}

#[test]
fn local_wallet_db_initializes_and_reports_empty_state() {
    let dir = tempfile::tempdir().unwrap();
    let db = dir.path().join("wallet.db");
    wallet_create_db(db.to_string_lossy().into_owned()).expect("create db");
    let status = wallet_status(db.to_string_lossy().into_owned()).expect("status");
    assert_eq!(status.balance_zat, 0);
    assert_eq!(status.spendable_zat, 0);
    assert!(!status.synced);
}

#[test]
fn pczt_signer_rejects_an_invalid_spend_signature() {
    // Negative check: `apply_spend_signature` must not accept a bogus signature.
    // The PCZT signer verifies it against the spend's `rk`.
    let path = std::env::var("ZKF_PCZT")
        .unwrap_or_else(|_| concat!(env!("CARGO_MANIFEST_DIR"), "/../test-pczt.bin").into());
    let Ok(bytes) = std::fs::read(&path) else {
        eprintln!("SKIP: no PCZT at {path}");
        return;
    };
    let parsed = frost_core_prototype::pczt::parse_orchard_spends_extract_only(&bytes)
        .expect("parse pczt");
    assert!(!parsed.spends.is_empty(), "test PCZT carries a spend");
    let sighash = hex::encode(parsed.sighash);
    let bogus = "00".repeat(64);
    let result = apply_spend_signature(
        bytes,
        sighash,
        0,
        bogus,
        "orchard".into(),
    );
    assert!(result.is_err(), "invalid signature must be rejected");
}

#[test]
fn signing_with_non_consecutive_participants_uses_explicit_ids() {
    // Participants 01 and 03: the package must be keyed by their real ids,
    // not by list position (this was a real bug fixed in Route F).
    let shares = run_dkg(vec![1, 2, 3]).expect("dkg");
    let s1 = shares[0].clone();
    let s3 = shares[2].clone();
    let alpha = "02".to_string() + &"00".repeat(31);
    let msg = "09".repeat(32);

    let session =
        frost_core_prototype::uniffi_api::Session::new(msg, alpha.clone(), s1.clone()).unwrap();
    let signer1 = frost_core_prototype::uniffi_api::Signer::new(s1.clone());
    let signer3 = frost_core_prototype::uniffi_api::Signer::new(s3.clone());
    let c1 = signer1.commit().unwrap();
    let c3 = signer3.commit().unwrap();
    let ids = vec![1u16, 3u16];
    let pkg = session
        .build_package_with_ids(ids.clone(), vec![c1, c3])
        .unwrap();
    let sh1 = signer1.sign_with_alpha(pkg.clone(), alpha.clone()).unwrap();
    let sh3 = signer3.sign_with_alpha(pkg.clone(), alpha.clone()).unwrap();
    assert!(signer1
        .verify_share(pkg.clone(), sh1.clone(), s1.verifying_share_hex(), alpha.clone())
        .unwrap());
    assert!(signer3
        .verify_share(pkg.clone(), sh3.clone(), s3.verifying_share_hex(), alpha.clone())
        .unwrap());
    let sig = session
        .aggregate_with_ids(ids, pkg, vec![sh1, sh3])
        .unwrap();
    let rk = session.randomized_group_key_hex();
    assert!(session.verify_final(sig, rk).unwrap());
}
