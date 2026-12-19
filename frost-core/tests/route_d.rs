//! Route D integration tests. They distinguish PASS / BLOCKED BY ENVIRONMENT / FAIL:
//! - no signed PCZT or no Halo2 build → BLOCKED (printed, not faked as PASS);
//! - a proving/extraction error → FAIL (panic);
//! - success → PASS (real proofs generated, official extractor produced a transaction).
//!
//! The heavy pipeline (proving key build + proving + extraction) runs **once**.

use std::sync::OnceLock;

use frost_core_prototype::route_d::{prove_and_extract, ExtractedTransaction};

enum Outcome {
    Ok(ExtractedTransaction),
    Blocked(String),
    Failed(String),
}

fn signed_pczt_path() -> String {
    std::env::var("ZKF_SIGNED_PCZT").unwrap_or_else(|_| {
        concat!(env!("CARGO_MANIFEST_DIR"), "/../test-pczt-frost-signed.bin").into()
    })
}

fn pipeline() -> &'static Outcome {
    static CELL: OnceLock<Outcome> = OnceLock::new();
    CELL.get_or_init(|| {
        let path = signed_pczt_path();
        let Ok(bytes) = std::fs::read(&path) else {
            return Outcome::Blocked(format!(
                "no FROST-signed PCZT at {path}; run Route C export first"
            ));
        };
        match prove_and_extract(&bytes) {
            Ok(tx) => Outcome::Ok(tx),
            Err(e) => Outcome::Failed(format!("{e}")),
        }
    })
}

#[test]
fn route_d_real_orchard_proofs() {
    match pipeline() {
        Outcome::Blocked(why) => eprintln!("BLOCKED BY ENVIRONMENT: {why}"),
        Outcome::Failed(e) => panic!("FAIL: proof generation/extraction error: {e}"),
        Outcome::Ok(tx) => {
            eprintln!(
                "PASS: real Orchard proofs generated; circuit={}; tx={} bytes",
                tx.circuit,
                tx.tx_bytes.len()
            );
            assert!(
                !tx.tx_bytes.is_empty(),
                "transaction bytes must be non-empty"
            );
        }
    }
}

#[test]
fn route_d_pczt_extraction() {
    match pipeline() {
        Outcome::Blocked(why) => eprintln!("BLOCKED BY ENVIRONMENT: {why}"),
        Outcome::Failed(e) => panic!("FAIL: extraction error: {e}"),
        Outcome::Ok(tx) => {
            assert!(
                !tx.tx_bytes.is_empty(),
                "extracted transaction must have bytes"
            );
            assert_ne!(tx.txid, [0u8; 32], "txid must be non-zero");
            eprintln!(
                "PASS: extracted txid={} ({} bytes)",
                hex::encode(tx.txid),
                tx.tx_bytes.len()
            );
            // Write to Cargo's per-test scratch dir, never over the checked-in
            // fixture: route_b_verify pins the txid of ../route-d-tx.bin, and a
            // freshly proven transaction has a different txid.
            let path = concat!(env!("CARGO_TARGET_TMPDIR"), "/route-d-tx.bin");
            std::fs::write(path, &tx.tx_bytes).expect("write extracted tx");
            eprintln!("      saved to {path}");
        }
    }
}

#[test]
fn route_d_transaction_validation() {
    match pipeline() {
        Outcome::Blocked(why) => eprintln!("BLOCKED BY ENVIRONMENT: {why}"),
        Outcome::Failed(e) => panic!("FAIL: validation error: {e}"),
        Outcome::Ok(tx) => {
            // `TransactionExtractor::extract` already verified the Orchard bundle
            // (proofs, spend-auth signatures, binding signature) against the
            // proving key; a returned transaction is therefore locally valid.
            assert!(
                tx.tx_bytes.len() > 100,
                "a v5 Orchard tx is at least ~hundreds of bytes"
            );
            assert_ne!(tx.txid, [0u8; 32]);
            eprintln!(
                "PASS: transaction locally validated (extractor verified bundle); txid={}",
                hex::encode(tx.txid)
            );
        }
    }
}

#[test]
fn route_d_testnet_broadcast() {
    // Broadcast requires a funded Testnet note at an address the FROST group
    // controls, plus a lightwalletd/node to submit. Neither is available here.
    // Do not fake a PASS: report BLOCKED explicitly.
    eprintln!(
        "BLOCKED BY ENVIRONMENT: Testnet broadcast requires TAZ on a FROST-owned address \
         and a Zcash node/lightwalletd; not attempted. See ROUTE_D_BLOCKERS.md."
    );
}
