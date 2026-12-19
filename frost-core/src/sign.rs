//! Two-of-three randomized RedPallas FROST signing for a single Orchard spend.
//!
//! The randomizer is the **PCZT's `alpha`** (see `FROST_CORE_IMPLEMENTATION.md`):
//! each signer computes `sk_i + alpha`; the aggregated signature is valid under
//! `rk = ak + alpha·G`, which is the PCZT spend's stored `rk`.
//!
//! All group/field arithmetic goes through [`crate::curve`] (frost_core traits),
//! so no particular `pasta_curves` version leaks into this module.

use std::collections::BTreeMap;

use frost_core::keys::{KeyPackage, PublicKeyPackage, VerifyingShare};
use frost_core::{round1, round2, Identifier, Signature, SigningPackage, VerifyingKey};
use frost_rerandomized::{RandomizedParams, Randomizer};
use rand_core::{CryptoRng, RngCore};

use crate::curve;
use crate::error::{Error, P};
use crate::Scalar;

/// A signing session: one message (sighash), one randomizer (PCZT alpha).
#[derive(Clone, Debug)]
pub struct Session {
    /// Deterministic identifier, used to bind nonces and prevent replay.
    pub id: [u8; 32],
    /// The message to sign: the shielded SIGHASH.
    pub message: [u8; 32],
    /// The randomizer `alpha` taken from the PCZT spend.
    pub alpha: Scalar,
    /// The group spend-authorizing public key `ak`.
    pub group_key: VerifyingKey<P>,
}

impl Session {
    pub fn new(id: [u8; 32], message: [u8; 32], alpha: Scalar, group_key: VerifyingKey<P>) -> Self {
        Session {
            id,
            message,
            alpha,
            group_key,
        }
    }

    /// `RandomizedParams` used for aggregation (and to re-check the group key).
    pub fn randomized_params(&self) -> RandomizedParams<P> {
        RandomizedParams::from_randomizer(&self.group_key, Randomizer::from_scalar(self.alpha))
    }

    /// The randomized group key `ak + alpha·G` as 32-byte point encoding.
    pub fn randomized_group_key_bytes(&self) -> [u8; 32] {
        let ak = self.group_key_ak_bytes();
        curve::derive_rk(&ak, &self.alpha).expect("valid ak and alpha")
    }

    fn group_key_ak_bytes(&self) -> [u8; 32] {
        self.group_key
            .serialize()
            .expect("group key serializes")
            .try_into()
            .expect("32-byte group key")
    }
}

/// Round 1: a signer generates fresh one-shot nonces + commitments.
pub fn round1(
    key_package: &KeyPackage<P>,
    rng: &mut (impl CryptoRng + RngCore),
) -> (round1::SigningNonces<P>, round1::SigningCommitments<P>) {
    round1::commit(key_package.signing_share(), rng)
}

/// Build the signing package from the quorum's commitments and the session message.
pub fn build_signing_package(
    commitments: &BTreeMap<Identifier<P>, round1::SigningCommitments<P>>,
    message: &[u8],
) -> SigningPackage<P> {
    SigningPackage::new(commitments.clone(), message)
}

/// Round 2: a signer produces its randomized signature share (`sk_i + alpha`).
pub fn round2(
    signing_package: &SigningPackage<P>,
    nonces: &round1::SigningNonces<P>,
    key_package: &KeyPackage<P>,
    alpha: Scalar,
) -> Result<round2::SignatureShare<P>, Error> {
    let randomizer = Randomizer::from_scalar(alpha);
    #[allow(deprecated)]
    frost_rerandomized::sign(signing_package, nonces, key_package, randomizer).map_err(Error::Frost)
}

/// Verify one signature share against the randomized verifying share
/// (`original + alpha·G`) and the randomized group key (`ak + alpha·G`).
pub fn verify_share(
    signing_package: &SigningPackage<P>,
    identifier: Identifier<P>,
    share: &round2::SignatureShare<P>,
    verifying_share: &VerifyingShare<P>,
    group_key: &VerifyingKey<P>,
    alpha: Scalar,
) -> Result<(), Error> {
    let orig: [u8; 32] = verifying_share
        .serialize()
        .map_err(|e| Error::ShareFile(e.to_string()))?
        .try_into()
        .map_err(|_| Error::Point("verifying share len".into()))?;
    let orig_el = curve::element_from_bytes(&orig)?;
    let randomized_vs_bytes = curve::element_to_bytes(&(orig_el + curve::g_mul(&alpha)));
    let randomized_vs =
        VerifyingShare::<P>::deserialize(&randomized_vs_bytes).map_err(Error::Frost)?;

    let gk: [u8; 32] = group_key
        .serialize()
        .map_err(|e| Error::ShareFile(e.to_string()))?
        .try_into()
        .map_err(|_| Error::Point("group key len".into()))?;
    let randomized_gk_bytes = curve::derive_rk(&gk, &alpha)?;
    let randomized_gk =
        VerifyingKey::<P>::deserialize(&randomized_gk_bytes).map_err(Error::Frost)?;

    frost_core::verify_signature_share(
        identifier,
        &randomized_vs,
        share,
        signing_package,
        &randomized_gk,
    )
    .map_err(Error::Frost)
}

/// Aggregate the quorum's shares into the final RedPallas signature.
///
/// `aggregate` internally verifies every share against the randomized verifying
/// shares and fails on any invalid input.
pub fn aggregate(
    signing_package: &SigningPackage<P>,
    signature_shares: &BTreeMap<Identifier<P>, round2::SignatureShare<P>>,
    public: &PublicKeyPackage<P>,
    session: &Session,
) -> Result<Signature<P>, Error> {
    Ok(frost_rerandomized::aggregate(
        signing_package,
        signature_shares,
        public,
        &session.randomized_params(),
    )?)
}

/// Verify the final signature against the PCZT spend's `rk` (32-byte encoding).
pub fn verify_final(message: &[u8], signature: &Signature<P>, rk: &[u8; 32]) -> Result<(), Error> {
    let verifying_key = VerifyingKey::<P>::deserialize(rk).map_err(Error::Frost)?;
    verifying_key
        .verify(message, signature)
        .map_err(Error::Frost)
}
