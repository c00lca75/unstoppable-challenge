//! PCZT round-trip: build a skeleton PCZT with the exact crate the Unstoppable
//! SDK uses (`Creator`), serialize it, and parse it back through our parser.
//!
//! This proves the parser accepts the real wire format (not just rejects junk).

use rand::rngs::OsRng;

use frost_core_prototype::ceremony::run;
use frost_core_prototype::pczt::parse_orchard_spends;
use frost_core_prototype::P;

fn ak_bytes() -> [u8; 32] {
    let c = run(&mut OsRng).expect("dkg");
    c.group_key
        .serialize()
        .expect("serialize")
        .try_into()
        .expect("32 bytes")
}

// NU6.3 consensus branch id (ZCASH_BRANCH_ID_NU6_3). The transaction version
// (v6, Ironwood) is implied by the branch.
const NU6_3_BRANCH_ID: u32 = 0x37a5_165b;
const COIN_TYPE: u32 = 133; // Zcash

#[test]
fn skeleton_pczt_parses_with_no_spends() {
    let ak = ak_bytes();
    let pczt = ::pczt::roles::creator::Creator::new(NU6_3_BRANCH_ID, 100, COIN_TYPE, None, None)
        .expect("known branch id")
        .build()
        .expect("skeleton builds");
    let bytes = pczt.serialize().expect("serializes");
    let parsed = parse_orchard_spends(&bytes, ak).expect("skeleton PCZT parses");
    assert_eq!(parsed.spends.len(), 0, "skeleton has no Orchard spends");
    assert_eq!(parsed.sighash.len(), 32);
}

#[test]
fn truncated_pczt_is_rejected() {
    let ak = ak_bytes();
    let pczt = ::pczt::roles::creator::Creator::new(NU6_3_BRANCH_ID, 100, COIN_TYPE, None, None)
        .unwrap()
        .build()
        .unwrap();
    let bytes = pczt.serialize().unwrap();
    let truncated = &bytes[..bytes.len() / 2];
    assert!(parse_orchard_spends(truncated, ak).is_err());
}

/// When a real wallet-built PCZT is present (exported from the SDK test harness),
/// confirm it contains a real Orchard spend. Skipped otherwise. The wallet's key
/// is not ours, so we do not assert `rk == ak + alpha·G` here.
#[test]
fn real_wallet_pczt_has_a_real_spend_when_available() {
    let path = std::env::var("ZKF_REAL_PCZT").unwrap_or_else(|_| {
        concat!(env!("CARGO_MANIFEST_DIR"), "/../test-pczt.bin").to_string()
    });
    let Ok(bytes) = std::fs::read(&path) else {
        eprintln!("skip: no real PCZT at {path}");
        return;
    };
    let parsed = frost_core_prototype::pczt::parse_orchard_spends_extract_only(&bytes)
        .expect("a real PCZT parses");
    assert!(
        !parsed.spends.is_empty(),
        "a wallet-built spend PCZT should contain at least one Orchard spend"
    );
    for s in &parsed.spends {
        assert_eq!(s.alpha.len(), 32);
        assert_eq!(s.rk.len(), 32);
    }
    eprintln!(
        "[real PCZT] {} spend(s), sighash {}, first alpha {}…",
        parsed.spends.len(),
        hex::encode(parsed.sighash),
        hex::encode(&parsed.spends[0].alpha[..4])
    );
}
