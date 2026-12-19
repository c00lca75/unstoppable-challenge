//! Host-side smoke test of the Route F wallet path against real testnet
//! lightwalletd. Not part of `cargo test`; run manually:
//!
//! ```sh
//! cargo run --features wallet --example wallet_smoke
//! ```
//!
//! It creates a fresh 2-of-3 vault (DKG in-process), imports the resulting
//! Orchard UFVK as a view-only account, syncs real compact blocks, prints the
//! real balance/height, and confirms that proposing a spend with no funds fails
//! honestly instead of fabricating inputs.

use frost_core_prototype::uniffi_api::{choose_viewing_material, run_dkg};
use frost_core_prototype::wallet_api::{
    default_server, wallet_history, wallet_import_vault, wallet_propose_pczt, wallet_status,
    wallet_sync,
};

fn main() {
    let dir = std::env::temp_dir().join("zkf-wallet-smoke");
    std::fs::create_dir_all(&dir).expect("tmpdir");
    let db = dir.join("wallet.db");
    let _ = std::fs::remove_file(&db);
    let path = db.to_string_lossy().into_owned();

    let shares = run_dkg(vec![1, 2, 3]).expect("dkg");
    let view = choose_viewing_material(shares[0].group_key_hex()).expect("viewing material");
    println!("vault ak       = {}", &shares[0].group_key_hex()[..32]);

    let server = default_server();
    let va = wallet_import_vault(
        path.clone(),
        view.fvk_hex.clone(),
        "smoke".into(),
        server.clone(),
    )
    .expect("import vault");
    println!("unified address= {}", va.unified_address);
    println!("birthday       = {}", va.birthday_height);

    let st = wallet_sync(path.clone(), server.clone()).expect("sync");
    println!(
        "sync: tip={} scanned={} balance={} spendable={} synced={}",
        st.chain_tip, st.scanned, st.balance_zat, st.spendable_zat, st.synced
    );

    let st2 = wallet_status(path.clone()).expect("status");
    println!("status: tip={} scanned={}", st2.chain_tip, st2.scanned);
    let hist = wallet_history(path.clone()).expect("history");
    println!("history rows   = {}", hist.len());

    match wallet_propose_pczt(path.clone(), va.unified_address.clone(), 10_000, None) {
        Ok(p) => println!(
            "UNEXPECTED: proposal with zero balance succeeded (fee {} )",
            p.fee_zat
        ),
        Err(e) => println!("propose on empty wallet rejected (expected): {e}"),
    }
}
