#[test]
fn route_d_inspect_real_pczt() {
    let path = std::env::var("ZKF_PCZT_OUT")
        .unwrap_or_else(|_| concat!(env!("CARGO_MANIFEST_DIR"), "/../test-pczt.bin").into());
    let Ok(bytes) = std::fs::read(&path) else { eprintln!("skip: no PCZT"); return; };
    let info = frost_core_prototype::pczt::inspect_pczt(&bytes).expect("inspect");
    eprintln!("[inspect] orchard_anchor={} ironwood_anchor={} actions={} spends={}",
        info.orchard_anchor, info.ironwood_anchor, info.orchard_actions, info.spends.len());
    for (i,s) in info.spends.iter().enumerate() {
        eprintln!("  spend[{i}] witness={} alpha={} fvk={} signed={}", s.has_witness, s.has_alpha, s.has_fvk, s.signed);
    }
    assert!(info.orchard_anchor, "orchard anchor must be present for proof generation");
    assert!(info.spends.iter().any(|s| s.has_witness), "a real spend must carry a witness");
}
