//! Route C (offline): FROST-authorize a REAL Orchard PCZT by splitting the wallet's
//! spend-authorizing key into 2-of-3 shares, signing each real spend with the PCZT
//! `alpha`, and applying the aggregated signatures. `apply_signature` re-verifies
//! every signature against the spend's `rk`, so success proves real FROST
//! authorization of a real spend (no broadcast).
//!
//! Gated: needs `test-pczt.bin` (real PCZT) and a disposable test `ask` file. Both
//! are regtest/test artifacts with no real funds. Skipped if absent.

#[test]
fn route_c_split_sign_real_pczt() {
    let pczt_path = std::env::var("ZKF_PCZT_OUT")
        .unwrap_or_else(|_| concat!(env!("CARGO_MANIFEST_DIR"), "/../test-pczt.bin").into());
    let ask_path =
        std::env::var("ZKF_ASK_OUT").unwrap_or_else(|_| "/tmp/opencode/zkf-ask-test.bin".into());

    let Ok(pczt) = std::fs::read(&pczt_path) else {
        eprintln!("skip: no real PCZT at {pczt_path}");
        return;
    };
    let Ok(ask_vec) = std::fs::read(&ask_path) else {
        eprintln!("skip: no disposable test ask at {ask_path}");
        return;
    };
    let ask: [u8; 32] = ask_vec.try_into().expect("32-byte ask");

    // Parse first (extract-only) to know how many real spends we have.
    let before = frost_core_prototype::pczt::parse_orchard_spends_extract_only(&pczt)
        .expect("real PCZT parses");
    assert!(!before.spends.is_empty(), "expected real Orchard spends");

    // Split ask into 2-of-3, sign each real spend with its alpha, apply.
    let signed = frost_core_prototype::split_sign::split_and_sign_pczt(&pczt, &ask)
        .expect("FROST split+sign+apply succeeds (apply_signature verifies each sig under rk)");

    // The signed PCZT must still parse and carry the spends.
    let after = frost_core_prototype::pczt::parse_orchard_spends_extract_only(&signed)
        .expect("signed PCZT parses");
    assert_eq!(after.spends.len(), before.spends.len());

    // Persist the signed PCZT for the SDK harness to prove + extract next.
    let out = "/tmp/opencode/zkf-signed-pczt.bin";
    std::fs::write(out, &signed).expect("write signed pczt");
    eprintln!(
        "[route C] FROST split-signed {} real spend(s); wrote {} ({} bytes)",
        before.spends.len(),
        out,
        signed.len()
    );
}
