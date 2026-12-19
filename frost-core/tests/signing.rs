//! Signing: any 2-of-3 subset, one cannot sign, randomized with PCZT alpha.

use std::collections::BTreeMap;

use frost_core::{round2, Identifier, VerifyingKey};
use rand::rngs::OsRng;

use frost_core_prototype::ceremony::run;
use frost_core_prototype::curve::random_scalar;
use frost_core_prototype::nonces::{signer_key, NonceStore};
use frost_core_prototype::sign::{self, Session};
use frost_core_prototype::{Scalar, P};

fn setup() -> (
    Vec<frost_core::keys::KeyPackage<P>>,
    frost_core::keys::PublicKeyPackage<P>,
    VerifyingKey<P>,
) {
    let c = run(&mut OsRng).expect("dkg");
    let kps: Vec<_> = c.participants.into_iter().map(|p| p.key_package).collect();
    (kps, c.public, c.group_key)
}

fn run_session(
    signer_indices: &[usize],
    alpha: Scalar,
    message: [u8; 32],
) -> (frost_core::Signature<P>, [u8; 32]) {
    let (kps, public, group_key) = setup();
    let session = Session::new([1u8; 32], message, alpha, group_key.clone());
    // A fresh directory per run: nonce files are keyed by session+signer and use create_new.
    let dir = tempfile::tempdir().unwrap();
    let store = NonceStore::new(dir.path()).expect("nonce store");

    let mut commitments = BTreeMap::new();
    for &idx in signer_indices {
        let kp = &kps[idx];
        let id = *kp.identifier();
        let (nonces, comms) = sign::round1(kp, &mut OsRng);
        store
            .persist(&session.id, &signer_key(&id), &nonces)
            .expect("persist nonces");
        commitments.insert(id, comms);
    }
    let signing_package = sign::build_signing_package(&commitments, &message);

    let mut shares: BTreeMap<Identifier<P>, round2::SignatureShare<P>> = BTreeMap::new();
    for &idx in signer_indices {
        let kp = &kps[idx];
        let id = *kp.identifier();
        let nonces = store
            .take(&session.id, &signer_key(&id))
            .expect("take nonces once");
        let share = sign::round2(&signing_package, &nonces, kp, alpha).expect("sign");
        sign::verify_share(
            &signing_package,
            id,
            &share,
            &kp.verifying_share(),
            &group_key,
            alpha,
        )
        .expect("share verifies");
        shares.insert(id, share);
    }

    let signature =
        sign::aggregate(&signing_package, &shares, &public, &session).expect("aggregate");
    (signature, session.randomized_group_key_bytes())
}

#[test]
fn any_two_of_three_can_sign_and_verifies_under_rk() {
    let alpha = random_scalar(&mut OsRng);
    let message = [7u8; 32];
    let subsets: [&[usize]; 3] = [&[0, 1], &[0, 2], &[1, 2]];
    for s in subsets {
        let (signature, rk) = run_session(s, alpha, message);
        sign::verify_final(&message, &signature, &rk)
            .expect("signature from any 2-of-3 subset verifies under rk = ak + alpha·G");
    }
}

#[test]
fn one_participant_cannot_sign() {
    let (kps, public, group_key) = setup();
    let alpha = random_scalar(&mut OsRng);
    let message = [9u8; 32];
    let dir = tempfile::tempdir().unwrap();
    let store = NonceStore::new(dir.path()).unwrap();
    let session = Session::new([2u8; 32], message, alpha, group_key);

    let kp = &kps[0];
    let id = *kp.identifier();
    let (nonces, comms) = sign::round1(kp, &mut OsRng);
    store
        .persist(&session.id, &signer_key(&id), &nonces)
        .unwrap();
    let mut commitments = BTreeMap::new();
    commitments.insert(id, comms);
    let sp = sign::build_signing_package(&commitments, &message);
    let nonces = store.take(&session.id, &signer_key(&id)).unwrap();
    // One commitment for a 2-of-3 group: the protocol refuses to even produce a share.
    let res = sign::round2(&sp, &nonces, kp, alpha);
    assert!(
        res.is_err(),
        "a single participant must not be able to sign (expected IncorrectNumberOfCommitments)"
    );
    // And aggregation with the single (nonexistent) share cannot succeed either.
    let mut shares = BTreeMap::new();
    if let Ok(share) = res {
        shares.insert(id, share);
    }
    assert!(sign::aggregate(&sp, &shares, &public, &session).is_err());
    let _ = public;
}

#[test]
fn wrong_alpha_does_not_verify_under_the_real_rk() {
    let (kps, public, group_key) = setup();
    let alpha = random_scalar(&mut OsRng);
    let wrong_alpha = random_scalar(&mut OsRng);
    let message = [3u8; 32];
    let dir = tempfile::tempdir().unwrap();
    let store = NonceStore::new(dir.path()).unwrap();

    let true_session = Session::new([4u8; 32], message, alpha, group_key.clone());
    let true_rk = true_session.randomized_group_key_bytes();

    // The signers are asked to sign with the wrong alpha.
    let session = Session::new([4u8; 32], message, wrong_alpha, group_key.clone());
    let mut commitments = BTreeMap::new();
    for idx in [0usize, 1] {
        let kp = &kps[idx];
        let id = *kp.identifier();
        let (nonces, comms) = sign::round1(kp, &mut OsRng);
        store
            .persist(&session.id, &signer_key(&id), &nonces)
            .unwrap();
        commitments.insert(id, comms);
    }
    let sp = sign::build_signing_package(&commitments, &message);
    let mut shares: BTreeMap<Identifier<P>, round2::SignatureShare<P>> = BTreeMap::new();
    for idx in [0usize, 1] {
        let kp = &kps[idx];
        let id = *kp.identifier();
        let nonces = store.take(&session.id, &signer_key(&id)).unwrap();
        shares.insert(id, sign::round2(&sp, &nonces, kp, wrong_alpha).unwrap());
    }
    let sig = sign::aggregate(&sp, &shares, &public, &session).expect("aggregates");
    assert!(
        sign::verify_final(&message, &sig, &true_rk).is_err(),
        "signature made with the wrong alpha must not verify under the real rk"
    );
    let wrong_rk = session.randomized_group_key_bytes();
    sign::verify_final(&message, &sig, &wrong_rk).expect("verifies under its own (wrong) rk");
}
