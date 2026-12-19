//! DKG: 3 participants, threshold 2; group key / FVK consistency.

use frost_core::Identifier;
use rand::rngs::OsRng;

use frost_core_prototype::ceremony::{run, CeremonyResult, THRESHOLD};
use frost_core_prototype::vault::{build_vault, default_viewing_material};
use frost_core_prototype::P;

fn ceremony() -> CeremonyResult {
    run(&mut OsRng).expect("dkg succeeds for 3 participants")
}

fn ak_bytes(gk: &frost_core::VerifyingKey<P>) -> [u8; 32] {
    gk.serialize()
        .expect("serialize")
        .try_into()
        .expect("32 bytes")
}

#[test]
fn dkg_three_participants_threshold_two() {
    let c = ceremony();
    assert_eq!(c.participants.len(), 3);
    assert!(c.public.min_signers().is_some_and(|t| t == THRESHOLD));
    for expected in [1u16, 2, 3] {
        assert!(c
            .participants
            .iter()
            .any(|p| p.identifier == Identifier::<P>::try_from(expected).unwrap()));
    }
}

#[test]
fn group_key_identical_across_participants() {
    let c = ceremony();
    for p in &c.participants {
        assert_eq!(p.key_package.verifying_key(), &c.group_key);
    }
}

#[test]
fn full_viewing_key_identical_across_participants() {
    let c = ceremony();
    let ak = ak_bytes(&c.group_key);
    let (nk, rivk) = default_viewing_material(ak, &mut OsRng);
    let vault = build_vault(ak, nk, rivk).expect("valid nk/rivk pair");
    for p in &c.participants {
        let their_ak = ak_bytes(p.key_package.verifying_key());
        let theirs = build_vault(their_ak, nk, rivk).expect("same vault");
        assert_eq!(theirs.fvk.to_bytes(), vault.fvk.to_bytes());
        assert_eq!(theirs.orchard_address, vault.orchard_address);
    }
}

#[test]
fn vault_address_is_stable_and_orchard_only() {
    let c = ceremony();
    let ak = ak_bytes(&c.group_key);
    let (nk, rivk) = default_viewing_material(ak, &mut OsRng);
    let vault = build_vault(ak, nk, rivk).expect("vault");
    assert_eq!(vault.orchard_address.len(), 43);
    // Rebuilding with the same material yields the same address.
    let again = build_vault(ak, nk, rivk).unwrap();
    assert_eq!(again.orchard_address, vault.orchard_address);
}

#[test]
fn signers_can_commit() {
    let c = ceremony();
    let signer = &c.participants[0].key_package;
    let (nonces, commitments) = frost_core_prototype::sign::round1(signer, &mut OsRng);
    let _ = (nonces, commitments);
}
