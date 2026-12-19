//! Exercise the UniFFI surface directly from Rust (the Kotlin layer is a thin
//! wrapper). Proves the FFI API is safe and functional: opaque shares, one-shot
//! nonces, 2-of-3 signing, no single-signer path.

use frost_core_prototype::curve::{random_scalar, scalar_to_bytes};
use frost_core_prototype::uniffi_api::*;
use rand::rngs::OsRng;

fn alpha_hex() -> String {
    let a = random_scalar(&mut OsRng);
    hex::encode(scalar_to_bytes(&a))
}

#[test]
fn ffi_2_of_3_end_to_end() {
    let shares = run_dkg(vec![1, 2, 3]).expect("dkg");
    assert_eq!(shares.len(), 3);
    let alpha = alpha_hex();
    let message = [7u8; 32];
    let session =
        Session::new(hex::encode(message), alpha.clone(), shares[0].clone()).expect("session");
    let rk = session.randomized_group_key_hex();

    // Signers 0 and 1 commit nonces.
    let s0 = Signer::new(shares[0].clone());
    let s1 = Signer::new(shares[1].clone());
    let c0 = s0.commit().expect("commit0");
    let c1 = s1.commit().expect("commit1");
    let pkg = session.build_package(vec![c0, c1]).expect("package");

    let sh0 = s0
        .sign_with_alpha(pkg.clone(), alpha.clone())
        .expect("sign0");
    let sh1 = s1
        .sign_with_alpha(pkg.clone(), alpha.clone())
        .expect("sign1");

    // Per-share verification.
    assert!(s0
        .verify_share(
            pkg.clone(),
            sh0.clone(),
            shares[0].verifying_share_hex(),
            alpha.clone()
        )
        .unwrap());
    assert!(s1
        .verify_share(
            pkg.clone(),
            sh1.clone(),
            shares[1].verifying_share_hex(),
            alpha.clone()
        )
        .unwrap());

    // Aggregate and verify against rk = ak + alpha·G.
    let sig = session
        .aggregate(pkg.clone(), vec![sh0, sh1])
        .expect("aggregate");
    assert!(session.verify_final(sig, rk).unwrap());

    // Nonce reuse: signing again with the same signer must fail.
    assert!(
        s0.sign_with_alpha(pkg, alpha).is_err(),
        "nonce reuse must be rejected"
    );
}

#[test]
fn ffi_single_signer_cannot_reach_threshold() {
    let shares = run_dkg(vec![1, 2, 3]).expect("dkg");
    let alpha = alpha_hex();
    let session = Session::new(hex::encode([1u8; 32]), alpha.clone(), shares[0].clone()).unwrap();
    let s0 = Signer::new(shares[0].clone());
    let c0 = s0.commit().unwrap();
    let pkg = session
        .build_package(vec![c0])
        .expect("package with one commitment");
    // A 2-of-3 package with one commitment: signing/aggregation cannot produce a valid signature.
    let res = s0.sign_with_alpha(pkg.clone(), alpha);
    // Either the signer refuses or aggregation with one share fails.
    let sig_ok = res
        .ok()
        .and_then(|sh| session.aggregate(pkg, vec![sh]).ok())
        .map(|sig| {
            session
                .verify_final(sig, session.randomized_group_key_hex())
                .unwrap_or(false)
        })
        .unwrap_or(false);
    assert!(
        !sig_ok,
        "one participant must not produce a valid signature"
    );
}

#[test]
fn ffi_verify_rk_rejects_wrong_alpha() {
    let shares = run_dkg(vec![1, 2, 3]).unwrap();
    let ak = shares[0].group_key_hex();
    let a = random_scalar(&mut OsRng);
    let alpha = hex::encode(scalar_to_bytes(&a));
    let wrong = alpha_hex();
    // Build a session to get rk for the correct alpha.
    let session = Session::new(hex::encode([2u8; 32]), alpha.clone(), shares[0].clone()).unwrap();
    let rk = session.randomized_group_key_hex();
    assert!(verify_rk(ak.clone(), alpha, rk.clone()).unwrap());
    assert!(!verify_rk(ak, wrong, rk).unwrap());
}
