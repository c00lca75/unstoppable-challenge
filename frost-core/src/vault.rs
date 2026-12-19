//! Shared Orchard viewing material and address from the FROST group key.
//!
//! A valid Orchard FullViewingKey is `ak ‖ nk ‖ rivk`. `ak` is the FROST group
//! spend-authorizing public key (from the DKG) as its 32-byte compressed
//! encoding. `nk` and `rivk` are **not** derivable from `ak`; per the
//! `zec-multisig` design they are chosen once, distributed with the shares, and
//! grant viewing only. `rivk` must be a scalar the commitment accepts.
//!
//! Orchard lives in `pasta_curves` 0.6 while FROST/reddsa use 0.5; the two meet
//! only through 32-byte point encodings, never through shared Rust types.

use orchard::keys::{FullViewingKey, Scope};
use rand_core::{CryptoRng, RngCore};

/// The shared vault's viewing material.
#[derive(Clone, Debug)]
pub struct Vault {
    pub fvk: FullViewingKey,
    /// The spend-authorizing public key `ak` (32-byte compressed encoding).
    pub ak: [u8; 32],
    /// The Orchard recipient (diversifier 0, external scope), raw 43 bytes.
    ///
    /// Any Zcash wallet that imports the FVK derives the same UA; the raw
    /// encoding is network-independent.
    pub orchard_address: [u8; 43],
}

/// Build the vault FVK from the group key bytes and the shared `nk`/`rivk`.
pub fn build_vault(ak: [u8; 32], nk: [u8; 32], rivk: [u8; 32]) -> Option<Vault> {
    let mut fvk_bytes = [0u8; 96];
    fvk_bytes[..32].copy_from_slice(&ak);
    fvk_bytes[32..64].copy_from_slice(&nk);
    fvk_bytes[64..].copy_from_slice(&rivk);
    let fvk = FullViewingKey::from_bytes(&fvk_bytes)?;

    let orchard_address = fvk.address_at(0u32, Scope::External);

    Some(Vault {
        fvk,
        ak,
        orchard_address: orchard_address.to_raw_address_bytes(),
    })
}

/// Deterministic viewing material for distributed vaults: every participant
/// derives the same `(nk, rivk)` from `ak` and a public context (the room id),
/// so all devices get the same FVK/UA without exchanging secrets.
#[cfg(feature = "wallet")]
pub fn deterministic_viewing_material(
    ak: [u8; 32],
    context: &[u8],
) -> Option<([u8; 32], [u8; 32])> {
    use sha2::{Digest, Sha256};
    for counter in 0u32..1024 {
        let derive = |label: &[u8]| -> [u8; 32] {
            let mut h = Sha256::new();
            h.update(b"zkf-det-view-v1");
            h.update(ak);
            h.update(context);
            h.update(counter.to_be_bytes());
            h.update(label);
            h.finalize().into()
        };
        let nk = derive(b"nk");
        let rivk = derive(b"rivk");
        if build_vault(ak, nk, rivk).is_some() {
            return Some((nk, rivk));
        }
    }
    None
}

/// Pick an `(nk, rivk)` pair that produces a valid FVK for the given `ak`.
/// `rivk` must be a valid scalar for the ivk commitment, which not every
/// 32-byte string is.
pub fn default_viewing_material(
    ak: [u8; 32],
    rng: &mut (impl CryptoRng + RngCore),
) -> ([u8; 32], [u8; 32]) {
    loop {
        let nk: [u8; 32] = rand::Rng::gen(rng);
        let rivk: [u8; 32] = rand::Rng::gen(rng);
        let mut bytes = [0u8; 96];
        bytes[..32].copy_from_slice(&ak);
        bytes[32..64].copy_from_slice(&nk);
        bytes[64..].copy_from_slice(&rivk);
        if FullViewingKey::from_bytes(&bytes).is_some() {
            return (nk, rivk);
        }
    }
}
