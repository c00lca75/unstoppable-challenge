//! Security: malformed inputs, nonce reuse, replay, invalid shares.

use std::collections::BTreeMap;

use frost_core::{round2, Identifier, VerifyingKey};
use rand::rngs::OsRng;

use frost_core_prototype::ceremony::run;
use frost_core_prototype::curve::{derive_rk, random_scalar, scalar_to_bytes};
use frost_core_prototype::nonces::{signer_key, NonceStore};
use frost_core_prototype::pczt::verify_rk;
use frost_core_prototype::sign::{self, Session};
use frost_core_prototype::P;

fn setup() -> (
    Vec<frost_core::keys::KeyPackage<P>>,
    frost_core::keys::PublicKeyPackage<P>,
    VerifyingKey<P>,
) {
    let c = run(&mut OsRng).expect("dkg");
    let kps: Vec<_> = c.participants.into_iter().map(|p| p.key_package).collect();
    (kps, c.public, c.group_key)
}

fn ak_bytes(gk: &VerifyingKey<P>) -> [u8; 32] {
    gk.serialize().unwrap().try_into().unwrap()
}

#[test]
fn nonce_reuse_is_rejected() {
    let (kps, _, group_key) = setup();
    let dir = tempfile::tempdir().unwrap();
    let store = NonceStore::new(dir.path()).unwrap();
    let session = Session::new([5u8; 32], [1u8; 32], random_scalar(&mut OsRng), group_key);

    let kp = &kps[0];
    let id = *kp.identifier();
    let (nonces, _) = sign::round1(kp, &mut OsRng);
    store
        .persist(&session.id, &signer_key(&id), &nonces)
        .unwrap();

    store
        .take(&session.id, &signer_key(&id))
        .expect("first take ok");
    assert!(
        store.take(&session.id, &signer_key(&id)).is_err(),
        "second take of the same nonces must be rejected"
    );
    assert!(store.is_used(&session.id, &signer_key(&id)).unwrap());
}

#[test]
fn restart_does_not_permit_nonce_reuse() {
    let (kps, _, group_key) = setup();
    let dir = tempfile::tempdir().unwrap();
    let session = Session::new([6u8; 32], [2u8; 32], random_scalar(&mut OsRng), group_key);

    let kp = &kps[0];
    let id = *kp.identifier();
    {
        let store = NonceStore::new(dir.path()).unwrap();
        let (nonces, _) = sign::round1(kp, &mut OsRng);
        store
            .persist(&session.id, &signer_key(&id), &nonces)
            .unwrap();
        store.take(&session.id, &signer_key(&id)).expect("take");
    }
    let store2 = NonceStore::new(dir.path()).unwrap();
    assert!(
        store2.take(&session.id, &signer_key(&id)).is_err(),
        "after a restart the used nonce must still be rejected"
    );
}

#[test]
fn wrong_alpha_rejected_by_rk_check() {
    let (_, _, group_key) = setup();
    let ak = ak_bytes(&group_key);
    let alpha = random_scalar(&mut OsRng);
    let wrong = random_scalar(&mut OsRng);
    let rk = derive_rk(&ak, &alpha).unwrap();
    verify_rk(ak, scalar_to_bytes(&alpha), &rk).expect("correct alpha passes");
    assert!(verify_rk(ak, scalar_to_bytes(&wrong), &rk).is_err());
}

#[test]
fn wrong_rk_rejected_by_rk_check() {
    let (_, _, group_key) = setup();
    let ak = ak_bytes(&group_key);
    let alpha = random_scalar(&mut OsRng);
    let wrong = random_scalar(&mut OsRng);
    let wrong_rk = derive_rk(&ak, &wrong).unwrap();
    assert!(verify_rk(ak, scalar_to_bytes(&alpha), &wrong_rk).is_err());
}

#[test]
fn invalid_signature_share_is_rejected() {
    let (kps, public, group_key) = setup();
    let alpha = random_scalar(&mut OsRng);
    let message = [8u8; 32];
    let dir = tempfile::tempdir().unwrap();
    let store = NonceStore::new(dir.path()).unwrap();
    let session = Session::new([9u8; 32], message, alpha, group_key.clone());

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

    let kp0 = &kps[0];
    let id0 = *kp0.identifier();
    let nonces0 = store.take(&session.id, &signer_key(&id0)).unwrap();
    let good = sign::round2(&sp, &nonces0, kp0, alpha).unwrap();

    // Corrupt signer 0's share.
    let mut bad_bytes = good.serialize();
    bad_bytes[0] ^= 0x01;
    let bad = round2::SignatureShare::<P>::deserialize(&bad_bytes).unwrap();

    assert!(
        sign::verify_share(&sp, id0, &bad, &kp0.verifying_share(), &group_key, alpha).is_err(),
        "per-share verification must reject a corrupted share"
    );

    let kp1 = &kps[1];
    let id1 = *kp1.identifier();
    let nonces1 = store.take(&session.id, &signer_key(&id1)).unwrap();
    let other_share = sign::round2(&sp, &nonces1, kp1, alpha).unwrap();
    let mut shares = BTreeMap::new();
    shares.insert(id0, bad);
    shares.insert(id1, other_share);
    assert!(
        sign::aggregate(&sp, &shares, &public, &session).is_err(),
        "aggregation must reject an invalid share"
    );
}

#[test]
fn malformed_pczt_bytes_rejected() {
    let (_, _, group_key) = setup();
    let ak = ak_bytes(&group_key);
    assert!(frost_core_prototype::pczt::parse_orchard_spends(b"not a pczt", ak).is_err());
}
