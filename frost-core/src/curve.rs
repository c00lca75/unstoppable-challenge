//! Thin wrappers over the ciphersuite's group/field, using only `frost_core`'s
//! re-exported traits (`Group`, `Field`). This avoids importing a particular
//! `pasta_curves` version: the types are exactly the ones the RedPallas FROST
//! ciphersuite uses (pasta_curves 0.5 under reddsa 0.5).

use frost_core::{Ciphersuite, Element, Field, Group, Scalar};
use rand_core::{CryptoRng, RngCore};

use crate::error::{Error, P};

type G = <P as Ciphersuite>::Group;
type F = <G as Group>::Field;

/// A random scalar of the ciphersuite field.
pub fn random_scalar(rng: &mut (impl CryptoRng + RngCore)) -> Scalar<P> {
    F::random(rng)
}

/// The multiplicative identity (one) of the scalar field.
pub fn one() -> Scalar<P> {
    F::one()
}

/// `-s` in the scalar field (no `Neg` bound in `frost_core::Field`).
pub fn neg_scalar(s: &Scalar<P>) -> Scalar<P> {
    F::zero() - *s
}

pub fn scalar_from_bytes(bytes: &[u8; 32]) -> Result<Scalar<P>, Error> {
    F::deserialize(bytes).map_err(|_| Error::Point("scalar".into()))
}

pub fn scalar_to_bytes(s: &Scalar<P>) -> [u8; 32] {
    let ser = F::serialize(s);
    let mut out = [0u8; 32];
    out.copy_from_slice(ser.as_ref());
    out
}

pub fn element_from_bytes(bytes: &[u8; 32]) -> Result<Element<P>, Error> {
    G::deserialize(bytes).map_err(|_| Error::Point("element".into()))
}

pub fn element_to_bytes(el: &Element<P>) -> [u8; 32] {
    let ser = G::serialize(el).expect("element serializes");
    let mut out = [0u8; 32];
    out.copy_from_slice(ser.as_ref());
    out
}

/// `s · G` for the ciphersuite generator `G`.
pub fn g_mul(s: &Scalar<P>) -> Element<P> {
    G::generator() * *s
}

/// `ak + alpha·G` as 32-byte point encoding.
pub fn derive_rk(ak: &[u8; 32], alpha: &Scalar<P>) -> Result<[u8; 32], Error> {
    let ak_el = element_from_bytes(ak)?;
    Ok(element_to_bytes(&(ak_el + g_mul(alpha))))
}
