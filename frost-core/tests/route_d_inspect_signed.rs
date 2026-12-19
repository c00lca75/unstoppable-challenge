#[test]
fn route_d_inspect_signed_pczt() {
    let path = concat!(env!("CARGO_MANIFEST_DIR"), "/../test-pczt-frost-signed.bin");
    let Ok(bytes) = std::fs::read(path) else { eprintln!("skip"); return; };
    let info = frost_core_prototype::pczt::inspect_pczt(&bytes).expect("inspect");
    eprintln!("[inspect signed] actions={} spends={}", info.orchard_actions, info.spends.len());
    for (i,s) in info.spends.iter().enumerate() {
        eprintln!("  spend[{i}] witness={} alpha={} fvk={} signed={}", s.has_witness, s.has_alpha, s.has_fvk, s.signed);
    }
    assert!(info.spends.iter().any(|s| s.has_witness), "signed PCZT must retain witness for proving");
}
