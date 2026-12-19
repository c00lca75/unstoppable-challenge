//! # frost-core-prototype
//!
//! Isolated 2-of-3 Orchard RedPallas FROST shared-wallet prototype.
//!
//! Design decisions (see `FROST_CORE_IMPLEMENTATION.md`):
//!
//! 1. **Randomizer comes from the PCZT, not from ZIP-312 `randomizer_generate`.**
//!    The Unstoppable SDK's Orchard PCZT spend carries `alpha` (created by the orchard
//!    builder at `build_for_pczt`, bound to `rk = ak + alpha·G`). The PCZT Signer role
//!    requires that exact alpha (`MissingSpendAuthRandomizer` / `WrongSpendAuthorizingKey`
//!    in `orchard::pczt::Signer::sign`). FROST therefore uses `alpha` as the
//!    re-randomization factor (`sk_i + alpha`, group key `ak + alpha·G`), producing a
//!    RedPallas signature valid under the PCZT's `rk`. This is the construction already
//!    proven on Zcash mainnet by `zec-multisig`.
//! 2. **The full spending key is never reconstructed.** DKG distributes `ask` as FROST
//!    shares; the Orchard proof needs only the FullViewingKey.
//! 3. **Nonces are one-shot and crash-safe** (see [`nonces`]).

pub mod ceremony;
pub mod curve;
pub mod error;
pub mod identity;
pub mod intent;
pub mod nonces;
pub mod pczt;
pub mod request_guard;
pub mod roster;
pub mod roster_hello;
pub mod route_d;
pub mod sign;
pub mod split_sign;
pub mod uniffi_api;
pub mod vault;

#[cfg(feature = "wallet")]
pub mod wallet_api;

#[cfg(feature = "wallet")]
pub mod distributed;

#[cfg(feature = "wallet")]
pub mod relay;

uniffi::setup_scaffolding!();

pub use error::Error;

/// The ciphersuite: FROST(Pallas, BLAKE2b-512), i.e. RedPallas / Orchard spend auth.
pub type P = reddsa::frost::redpallas::PallasBlake2b512;

/// The ciphersuite's scalar (the randomizer `alpha` type).
pub type Scalar = frost_core::Scalar<P>;
/// The ciphersuite's group element.
pub type Element = frost_core::Element<P>;
