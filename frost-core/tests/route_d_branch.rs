#[test]
fn route_d_branch_id() {
    let b = std::fs::read(concat!(env!("CARGO_MANIFEST_DIR"), "/../test-pczt.bin")).unwrap();
    let p = ::pczt::Pczt::parse(&b).unwrap();
    let bid = *p.global().consensus_branch_id();
    let ver = *p.global().tx_version();
    eprintln!("[branch] tx_version={} consensus_branch_id=0x{:08x}", ver, bid);
}
