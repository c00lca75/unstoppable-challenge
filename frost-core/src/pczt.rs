//! PCZT Orchard-spend parser against the **exact** PCZT crate revision the
//! pinned Unstoppable SDK resolves (`horizontalsystems/librustzcash` rev
//! `193a8d49…`, crate `pczt`, features `orchard`,`signer`).
//!
//! Extracts per spend: the randomizer `alpha` (32-byte scalar), the randomized
//! key `rk` (32-byte point), the nullifier and value, and the shielded SIGHASH.
//!
//! Orchard/pczt use `pasta_curves` 0.6; the FROST side uses 0.5. Types never
//! cross the boundary — only 32-byte encodings do. `rk == ak + alpha·G` is
//! checked in the FROST ciphersuite's field via [`crate::curve`].

use std::cell::RefCell;

use ff::PrimeField;
use pczt::roles::signer::Signer;
use pczt::roles::verifier::{OrchardError, Verifier};
use pczt::Pczt;

use crate::curve;
use crate::error::Error;

#[derive(Clone, Debug)]
pub struct SpendInfo {
    /// The shielded pool this spend belongs to: `"orchard"` or `"ironwood"`.
    pub pool: &'static str,
    /// The action index within that bundle.
    pub action_index: u32,
    /// The PCZT spend randomizer `alpha` (32-byte scalar encoding).
    pub alpha: [u8; 32],
    /// The randomized verification key `rk` (32-byte point encoding).
    pub rk: [u8; 32],
    /// The note nullifier.
    pub nullifier: [u8; 32],
    /// The input value in zatoshi, if present.
    pub value: Option<u64>,
}

/// The Orchard spends of a PCZT plus the shielded SIGHASH it must be signed over.
#[derive(Clone, Debug)]
pub struct ParsedSpends {
    pub spends: Vec<SpendInfo>,
    pub sighash: [u8; 32],
}

/// Verify `rk == ak + alpha·G` from 32-byte encodings.
pub fn verify_rk(ak: [u8; 32], alpha: [u8; 32], rk: &[u8; 32]) -> Result<(), Error> {
    let a = curve::scalar_from_bytes(&alpha)?;
    let expected = curve::derive_rk(&ak, &a)?;
    if expected != *rk {
        return Err(Error::InvalidRandomizer("rk != ak + alpha·G".into()));
    }
    Ok(())
}

/// Parse a serialized PCZT, extract every Orchard spend, validate `rk`, and
/// compute the shielded SIGHASH. `ak` is the FROST group key (32-byte encoding).
pub fn parse_orchard_spends(pczt_bytes: &[u8], ak: [u8; 32]) -> Result<ParsedSpends, Error> {
    parse_impl(pczt_bytes, Some(ak))
}

/// Extract spends and the SIGHASH **without** the `rk` check. Used to inspect a
/// real PCZT built for a foreign key (e.g. the SDK test wallet): it proves the
/// parser handles a real Orchard spend even when its `ak` is not ours.
pub fn parse_orchard_spends_extract_only(pczt_bytes: &[u8]) -> Result<ParsedSpends, Error> {
    parse_impl(pczt_bytes, None)
}

fn parse_impl(pczt_bytes: &[u8], ak: Option<[u8; 32]>) -> Result<ParsedSpends, Error> {
    let pczt = Pczt::parse(pczt_bytes).map_err(|e| Error::PcztParse(e.to_string()))?;

    let spends = RefCell::new(Vec::new());
    let collect = |pool: &'static str, bundle: &orchard::pczt::Bundle| -> Result<(), OrchardError<String>> {
        for (action_index, action) in bundle.actions().iter().enumerate() {
            let spend = action.spend();
            // Output-only (padding) actions have no spend.
            let Some(alpha_scalar) = spend.alpha() else {
                continue;
            };
            let alpha: [u8; 32] = alpha_scalar.to_repr();
            let rk: [u8; 32] = spend.rk().into();
            if let Some(ak) = ak {
                verify_rk(ak, alpha, &rk).map_err(|e| OrchardError::Custom(e.to_string()))?;
            }
            let nullifier: [u8; 32] = spend.nullifier().to_bytes();
            let value = spend.value().map(|v| v.inner());
            spends.borrow_mut().push(SpendInfo {
                pool,
                action_index: action_index as u32,
                alpha,
                rk,
                nullifier,
                value,
            });
        }
        Ok(())
    };
    let map_err = |e: OrchardError<String>| {
        Error::PcztVerify(match e {
            OrchardError::Custom(s) => s,
            other => format!("{other:?}"),
        })
    };
    let verified = Verifier::new(pczt)
        .with_orchard::<String, _>(|bundle| collect("orchard", bundle))
        .map_err(map_err)?
        .with_ironwood::<String, _>(|bundle| collect("ironwood", bundle))
        .map_err(map_err)?;

    let pczt = verified.finish();
    let sighash = Signer::new(pczt)
        .map_err(|e| Error::PcztSigner(format!("{e:?}")))?
        .shielded_sighash();

    Ok(ParsedSpends {
        spends: spends.into_inner(),
        sighash,
    })
}

// ---- Route D audit: inspection of what a PCZT carries for proof/extraction ----

#[derive(Clone, Debug)]
pub struct SpendInspection {
    pub has_witness: bool,
    pub has_alpha: bool,
    pub has_fvk: bool,
    pub signed: bool,
}

#[derive(Clone, Debug)]
pub struct PcztInspection {
    pub orchard_anchor: bool,
    pub ironwood_anchor: bool,
    pub orchard_actions: usize,
    pub spends: Vec<SpendInspection>,
}

/// Inspect a PCZT: does it carry the anchor, witnesses, fvk, alpha, signatures?
pub fn inspect_pczt(pczt_bytes: &[u8]) -> Result<PcztInspection, Error> {
    use std::cell::Cell;
    let pczt = Pczt::parse(pczt_bytes).map_err(|e| Error::PcztParse(e.to_string()))?;
    let orchard_anchor = Cell::new(false);
    let ironwood_anchor = Cell::new(false);
    let orchard_actions = Cell::new(0usize);
    let spends = RefCell::new(Vec::new());
    let v = Verifier::new(pczt)
        .with_orchard::<String, _>(|b| {
            orchard_anchor.set(true); // Anchor is a struct (always structurally present)
            orchard_actions.set(b.actions().len());
            for a in b.actions() {
                let s = a.spend();
                spends.borrow_mut().push(SpendInspection {
                    has_witness: s.witness().is_some(),
                    has_alpha: s.alpha().is_some(),
                    has_fvk: s.fvk().is_some(),
                    signed: s.spend_auth_sig().is_some(),
                });
            }
            Ok(())
        })
        .map_err(|e| Error::PcztVerify(format!("{e:?}")))?;
    let v = v
        .with_ironwood::<String, _>(|_b| {
            ironwood_anchor.set(true);
            Ok(())
        })
        .map_err(|e| Error::PcztVerify(format!("{e:?}")))?;
    let _ = v.finish();
    Ok(PcztInspection {
        orchard_anchor: orchard_anchor.get(),
        ironwood_anchor: ironwood_anchor.get(),
        orchard_actions: orchard_actions.get(),
        spends: spends.into_inner(),
    })
}
