//! Route G relay server: `zkf-relay [host:port]` (default `0.0.0.0:9735`).
//!
//! It is a dumb, untrusted message log: no keys, no passphrases, no plaintext
//! shares. Run it on a host reachable by the participants.

fn main() {
    let addr = std::env::args()
        .nth(1)
        .unwrap_or_else(|| "0.0.0.0:9735".to_string());
    if let Err(e) = frost_core_prototype::relay::serve(&addr) {
        eprintln!("zkf-relay: {e}");
        std::process::exit(1);
    }
}
