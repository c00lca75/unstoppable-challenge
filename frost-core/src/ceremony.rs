//! Three-party, threshold-2 distributed key generation over RedPallas.
//!
//! Wraps the audited `frost-core` DKG (`frost_core::keys::dkg`). No trusted dealer:
//! the spend-authorizing key `ask` exists only as three shares, never reconstructed.

use std::collections::BTreeMap;

use frost_core::keys::{dkg, KeyPackage, PublicKeyPackage, VerifyingShare};
use frost_core::{Identifier, VerifyingKey};
use rand_core::{CryptoRng, RngCore};

use crate::error::{Error, P};

pub const THRESHOLD: u16 = 2;
pub const MAX_SIGNERS: u16 = 3;

/// One participant's threshold key material after the ceremony.
#[derive(Clone)]
pub struct ParticipantKeys {
    pub identifier: Identifier<P>,
    pub key_package: KeyPackage<P>,
}

/// Result of the full 3-party ceremony.
#[derive(Clone)]
pub struct CeremonyResult {
    pub participants: Vec<ParticipantKeys>,
    /// The group spend-authorizing public key `ak`.
    pub group_key: VerifyingKey<P>,
    /// Verifying shares of all participants + group key, used by the aggregator.
    pub public: PublicKeyPackage<P>,
}

/// Runs the 3-party, 2-of-3 DKG in-process and returns each participant's
/// [`KeyPackage`] plus the shared [`PublicKeyPackage`].
pub fn run(rng: &mut (impl CryptoRng + RngCore)) -> Result<CeremonyResult, Error> {
    let ids =
        [1u16, 2, 3].map(|n| Identifier::<P>::try_from(n).expect("1,2,3 are valid identifiers"));

    // Round 1: each participant generates its secret polynomial + broadcast package.
    let mut secrets1 = Vec::new();
    let mut packages1 = BTreeMap::new();
    for id in ids {
        let (secret, package) = dkg::part1::<P, _>(id, MAX_SIGNERS, THRESHOLD, &mut *rng)?;
        secrets1.push((id, secret));
        packages1.insert(id, package);
    }

    // Round 2: each participant computes its round-2 secret and the round-2
    // packages addressed to the other participants.
    let mut secrets2 = Vec::new();
    // received[recipient][sender] = round2::Package
    let mut received2: BTreeMap<Identifier<P>, BTreeMap<Identifier<P>, dkg::round2::Package<P>>> =
        BTreeMap::new();

    for (id, secret1) in &secrets1 {
        let others: BTreeMap<_, _> = packages1
            .iter()
            .filter(|(other, _)| *other != id)
            .map(|(k, v)| (*k, v.clone()))
            .collect();
        let (secret2, outgoing2) = dkg::part2::<P>(secret1.clone(), &others)?;
        secrets2.push((*id, secret2));
        for (recipient, pkg2) in outgoing2 {
            received2.entry(recipient).or_default().insert(*id, pkg2);
        }
    }

    // Round 3: each participant finishes with its KeyPackage and the PublicKeyPackage.
    let mut participants = Vec::new();
    let mut group_key = None;
    let mut public = None;

    for (id, secret2) in secrets2 {
        let others1: BTreeMap<_, _> = packages1
            .iter()
            .filter(|(other, _)| *other != &id)
            .map(|(k, v)| (*k, v.clone()))
            .collect();
        let received: BTreeMap<_, _> = received2[&id].clone();
        let (key_package, public_package) = dkg::part3::<P>(&secret2, &others1, &received)?;

        // Every participant must derive the same group key.
        match &group_key {
            Some(gk) => {
                if gk != public_package.verifying_key() {
                    return Err(Error::ShareFile(
                        "group key mismatch across participants".into(),
                    ));
                }
            }
            None => group_key = Some(public_package.verifying_key().clone()),
        }
        public = Some(public_package);
        participants.push(ParticipantKeys {
            identifier: id,
            key_package,
        });
    }

    Ok(CeremonyResult {
        participants,
        group_key: group_key.expect("three participants"),
        public: public.expect("three participants"),
    })
}

/// The participants' public verifying shares as a map, for a serializable record.
pub fn verifying_shares_map(participants: &[ParticipantKeys]) -> BTreeMap<Vec<u8>, Vec<u8>> {
    participants
        .iter()
        .map(|p| {
            (
                p.identifier.serialize(),
                p.key_package
                    .verifying_share()
                    .serialize()
                    .unwrap_or_default(),
            )
        })
        .collect()
}

/// Rebuild a [`PublicKeyPackage`] from serialized records.
pub fn public_package_from_records(
    verifying_shares: &BTreeMap<Vec<u8>, Vec<u8>>,
    group_key_bytes: &[u8],
) -> Result<PublicKeyPackage<P>, Error> {
    let map = verifying_shares
        .iter()
        .map(|(id_bytes, vs_bytes)| {
            let id = Identifier::<P>::deserialize(id_bytes)
                .map_err(|e| Error::ShareFile(format!("identifier: {e}")))?;
            let vs = VerifyingShare::<P>::deserialize(vs_bytes)
                .map_err(|e| Error::ShareFile(format!("verifying share: {e}")))?;
            Ok((id, vs))
        })
        .collect::<Result<BTreeMap<_, _>, Error>>()?;
    let gk = VerifyingKey::<P>::deserialize(group_key_bytes)
        .map_err(|e| Error::ShareFile(format!("group key: {e}")))?;
    Ok(PublicKeyPackage::new(map, gk, Some(THRESHOLD)))
}
