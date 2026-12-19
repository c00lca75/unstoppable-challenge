//! Route D: turn a FROST-authorized PCZT into a **real, valid Zcash transaction**
//! by generating the Orchard Halo2 proofs and running the official PCZT
//! transaction extractor. No wallet DB is required: the PCZT carries the anchor,
//! witnesses, note data and fvk, and the extractor verifies the proofs and the
//! (already applied) spend-authorization signatures.
//!
//! The FROST signing itself is Route C (`split_sign::split_and_sign_pczt`); this
//! module only proves and extracts — it does not change the FROST core.

use orchard::circuit::{OrchardCircuitVersion, ProvingKey, VerifyingKey};
use pczt::roles::prover::Prover;
use pczt::roles::tx_extractor::TransactionExtractor;
use pczt::Pczt;

use rand10::rand_core::UnwrapErr;
use rand10::rngs::SysRng;

use crate::error::Error;

pub struct ExtractedTransaction {
    /// Serialized v5/v6 transaction bytes (ready to broadcast).
    pub tx_bytes: Vec<u8>,
    /// The transaction id (32 bytes, as on the wire).
    pub txid: [u8; 32],
    /// The Orchard circuit version used to prove/verify.
    pub circuit: &'static str,
}

/// Map the PCZT's consensus branch id to the Orchard circuit version, matching
/// `orchard::bundle::BundleVersion::circuit_version()`:
/// NU6.3+ → PostNu6_3, NU6.2 → FixedPostNu6_2, earlier (NU5..NU6.1) → InsecurePreNu6_2.
fn circuit_for(branch_id: u32) -> (OrchardCircuitVersion, &'static str) {
    match branch_id {
        0x37a5_165b => (OrchardCircuitVersion::PostNu6_3, "PostNu6_3 (NU6.3)"),
        0x7719_0ad9 => (OrchardCircuitVersion::PostNu6_3, "PostNu6_3 (NU7)"),
        0x42e1_3092 => (OrchardCircuitVersion::PostNu6_3, "PostNu6_3 (NU8)"),
        0x5437_f330 => (
            OrchardCircuitVersion::FixedPostNu6_2,
            "FixedPostNu6_2 (NU6.2)",
        ),
        _ => (
            OrchardCircuitVersion::InsecurePreNu6_2,
            "InsecurePreNu6_2 (NU5..NU6.1)",
        ),
    }
}

/// Prove the Orchard bundle of `pczt_bytes` and extract the final transaction.
///
/// Preconditions (verified, not assumed): the PCZT carries the anchor and the
/// spend witnesses, and all spend-authorization signatures are already applied
/// (Route C). `extract()` re-verifies the Orchard bundle (proofs, signatures,
/// binding signature) before returning the transaction.
pub fn prove_and_extract(pczt_bytes: &[u8]) -> Result<ExtractedTransaction, Error> {
    let pczt = Pczt::parse(pczt_bytes).map_err(|e| Error::PcztParse(e.to_string()))?;
    let branch_id = *pczt.global().consensus_branch_id();
    let (circuit, circuit_name) = circuit_for(branch_id);

    let pk = ProvingKey::build(circuit);
    let vk = VerifyingKey::build(circuit);

    let mut prover = Prover::new(pczt);
    if prover.requires_orchard_proof() {
        prover = prover
            .create_orchard_proof(UnwrapErr(SysRng), &pk)
            .map_err(|e| Error::PcztSigner(format!("orchard proof: {e:?}")))?;
    }
    if prover.requires_ironwood_proof() {
        prover = prover
            .create_ironwood_proof(UnwrapErr(SysRng), &pk)
            .map_err(|e| Error::PcztSigner(format!("ironwood proof: {e:?}")))?;
    }
    let proved = prover.finish();

    // Official PCZT extraction: assembles the transaction, creates the binding
    // signatures, and verifies the Orchard bundle against the proving key.
    let tx = TransactionExtractor::new(proved)
        .with_orchard(&vk)
        .extract(UnwrapErr(SysRng))
        .map_err(|e| Error::PcztSigner(format!("extract: {e:?}")))?;

    let txid = tx.txid();
    let txid_bytes: [u8; 32] = *txid.as_ref();
    let mut tx_bytes = Vec::new();
    tx.write(&mut tx_bytes).map_err(Error::Io)?;

    Ok(ExtractedTransaction {
        tx_bytes,
        txid: txid_bytes,
        circuit: circuit_name,
    })
}
