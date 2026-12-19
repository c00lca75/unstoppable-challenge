//! Route B stage 1: independently recompute the ZIP-244 transaction id from the
//! serialized transaction bytes (not from the extractor's cached value).
use std::io::Cursor;
use zcash_primitives::transaction::Transaction;
use zcash_protocol::consensus::BranchId;

const EXPECTED_TXID: &str = "ded8dbbcd5cad0e693584f5f61ce145e74e9e17da08042a77e5c1b4b59cda973";

#[test]
fn route_b_independent_txid_matches() {
    let path = std::env::var("ZKF_TX")
        .unwrap_or_else(|_| concat!(env!("CARGO_MANIFEST_DIR"), "/../route-d-tx.bin").into());
    let bytes = std::fs::read(&path).expect("read tx");
    eprintln!("[tx] {} bytes from {path}", bytes.len());

    // Independent recomputation: parse the wire bytes and derive the txid (ZIP-244).
    let tx = Transaction::read(Cursor::new(&bytes), BranchId::Nu5).expect("parse tx");
    let txid = hex::encode(tx.txid().as_ref());
    eprintln!("[independent txid] {txid}");
    assert_eq!(
        txid, EXPECTED_TXID,
        "ZIP-244 txid must match the extraction's txid"
    );

    // Serialization round-trip stability.
    let mut reser = Vec::new();
    tx.write(&mut reser).expect("serialize tx");
    assert_eq!(
        reser, bytes,
        "re-serialization must reproduce the same bytes"
    );
    let tx2 = Transaction::read(Cursor::new(&reser), BranchId::Nu5).expect("reparse");
    assert_eq!(
        hex::encode(tx2.txid().as_ref()),
        txid,
        "txid stable across round-trip"
    );
    eprintln!("[ok] txid verified independently and stable (ZIP-244)");
}
