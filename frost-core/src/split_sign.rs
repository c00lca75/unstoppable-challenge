//! Route C: authorize a **real** PCZT with a FROST share set created by
//! splitting an existing Orchard spend-authorizing key (trusted dealer), without
//! a DKG and without the group key ever being assembled at signing time.
//!
//! This is for the offline integration harness (regtest, no broadcast). It is
//! NOT ZIP-312 compliance: the randomizer is the PCZT-bound `alpha`.
//!
//! `ask_bytes` is the spend-authorizing key (32-byte scalar). It is used only to
//! produce FROST shares in-process; it is not returned or logged.

use std::collections::BTreeMap;

use ff::PrimeField;
use frost_rerandomized::{RandomizedParams, Randomizer};
use pczt::roles::low_level_signer::{OrchardParseError, Signer as LowLevelSigner};
use pczt::roles::signer::Signer as SighashSigner;
use pczt::Pczt;
use reddsa::frost::redpallas::{keys, round1, Identifier, SigningPackage, VerifyingKey};

use crate::curve;
use crate::error::{Error, P};

#[derive(Debug)]
enum ApplyErr {
    Parse(OrchardParseError),
    Apply(orchard::pczt::SignerError),
}

impl From<OrchardParseError> for ApplyErr {
    fn from(e: OrchardParseError) -> Self {
        ApplyErr::Parse(e)
    }
}
impl From<orchard::pczt::SignerError> for ApplyErr {
    fn from(e: orchard::pczt::SignerError) -> Self {
        ApplyErr::Apply(e)
    }
}

/// `(action index, alpha)` for every Orchard spend still awaiting a signature.
fn real_spend_randomizers(pczt: &Pczt) -> Result<Vec<(usize, [u8; 32])>, Error> {
    let mut found = Vec::new();
    let _ = LowLevelSigner::new(pczt.clone())
        .sign_orchard_with::<ApplyErr, _>(|_p, bundle, _m| {
            for (i, a) in bundle.actions_mut().iter().enumerate() {
                if a.spend().spend_auth_sig().is_none() {
                    if let Some(alpha) = a.spend().alpha() {
                        let mut b = [0u8; 32];
                        b.copy_from_slice(alpha.to_repr().as_ref());
                        found.push((i, b));
                    }
                }
            }
            Ok(())
        })
        .map_err(|e| Error::PcztSigner(format!("{e:?}")))?;
    Ok(found)
}

/// Split `ask` into 2-of-3 FROST shares, sign every real Orchard spend of `pczt`
/// with the PCZT `alpha`, and apply the aggregated RedPallas signatures.
///
/// Returns the serialized signed PCZT.
pub fn split_and_sign_pczt(pczt_bytes: &[u8], ask_bytes: &[u8; 32]) -> Result<Vec<u8>, Error> {
    let pczt = Pczt::parse(pczt_bytes).map_err(|e| Error::PcztParse(e.to_string()))?;

    // The shielded SIGHASH this PCZT authorizes.
    let sighash = SighashSigner::new(pczt.clone())
        .map_err(|e| Error::PcztSigner(format!("{e:?}")))?
        .shielded_sighash();

    let requests = real_spend_randomizers(&pczt)?;

    // Split the existing spend-authorizing key into 3 shares, threshold 2.
    let sk = reddsa::frost::redpallas::SigningKey::deserialize(ask_bytes).map_err(Error::Frost)?;
    let (shares, pubkeys) = keys::split(
        &sk,
        3,
        2,
        keys::IdentifierList::Default,
        &mut rand::rngs::OsRng,
    )
    .map_err(Error::Frost)?;
    let group_key: VerifyingKey = pubkeys.verifying_key().clone();

    // The two signers we use (any two shares work).
    let key_packages: Vec<keys::KeyPackage> = shares
        .values()
        .take(2)
        .map(|s| keys::KeyPackage::try_from(s.clone()).map_err(Error::Frost))
        .collect::<Result<_, _>>()?;

    // Sign each real spend over the same SIGHASH under its own alpha.
    let mut signatures: Vec<(usize, [u8; 64])> = Vec::with_capacity(requests.len());
    for (idx, alpha_bytes) in &requests {
        let alpha = curve::scalar_from_bytes(alpha_bytes)?;

        let mut commitments = BTreeMap::new();
        let mut nonces = Vec::new();
        for kp in &key_packages {
            let (n, c) = round1::commit(kp.signing_share(), &mut rand::rngs::OsRng);
            nonces.push(n);
            commitments.insert(*kp.identifier(), c);
        }
        let pkg = SigningPackage::new(commitments, &sighash);

        let mut sig_shares = BTreeMap::new();
        for (kp, n) in key_packages.iter().zip(nonces.iter()) {
            let sh = frost_rerandomized::sign(&pkg, n, kp, Randomizer::from_scalar(alpha))
                .map_err(Error::Frost)?;
            sig_shares.insert(*kp.identifier(), sh);
        }
        let params = RandomizedParams::from_randomizer(&group_key, Randomizer::from_scalar(alpha));
        let sig = frost_rerandomized::aggregate(&pkg, &sig_shares, &pubkeys, &params)
            .map_err(Error::Frost)?;
        let sig_bytes: [u8; 64] = sig
            .serialize()
            .map_err(Error::Frost)?
            .try_into()
            .map_err(|_| Error::Point("signature length".into()))?;
        signatures.push((*idx, sig_bytes));
    }

    // Apply the aggregated signatures into the PCZT (this re-verifies each
    // signature against the spend's `rk` before accepting).
    let signed = LowLevelSigner::new(pczt)
        .sign_orchard_with::<ApplyErr, _>(|_p, bundle, _m| {
            for (idx, sig_bytes) in &signatures {
                let sig = orchard::primitives::redpallas::Signature::<
                    orchard::primitives::redpallas::SpendAuth,
                >::from(*sig_bytes);
                bundle.actions_mut()[*idx].apply_signature(sighash, sig)?;
            }
            Ok(())
        })
        .map_err(|e| Error::PcztSigner(format!("{e:?}")))?;

    signed
        .finish()
        .serialize()
        .map_err(|e| Error::PcztParse(format!("{e:?}")))
}
