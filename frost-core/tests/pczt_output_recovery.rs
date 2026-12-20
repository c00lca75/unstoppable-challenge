//! The builder leaves no `ock` in a PCZT, so a signer can read a payment's
//! outputs (recipient, value, memo) only with the vault's own OVKs. Without
//! them every output is unreadable and the payment cannot be signed at all.
#![cfg(feature = "wallet")]

mod common;

use common::{ak_of, fvk_from, payment, MEMO};
use frost_core_prototype::intent;
use orchard::keys::{FullViewingKey, Scope};

fn inspect(bytes: &[u8], vault: &FullViewingKey, keys: Option<&FullViewingKey>) -> intent::PcztReview {
    let address = vault.address_at(0u32, Scope::External).to_raw_address_bytes();
    intent::inspect_pczt_for_vault(bytes, ak_of(vault), Some(address), keys).expect("inspect")
}

#[test]
fn builder_pczt_is_readable_with_the_vault_ovks() {
    let vault = fvk_from(&mut rand::rngs::OsRng);
    let review = inspect(&payment(&vault, false), &vault, Some(&vault));
    assert!(
        review.intent.is_signable(),
        "unreadable: {:?}",
        review.intent.unknown_outputs
    );
    assert!(review.single_alpha.is_some(), "one own spend, one randomizer");

    let paid: Vec<_> = review.intent.outputs.iter().filter(|o| o.value_zat > 0).collect();
    let pay = paid.iter().find(|o| !o.is_change).expect("payment output");
    assert_eq!(pay.value_zat, 25_000_000);
    assert!(pay.memo_known);
    assert!(pay.memo.starts_with(MEMO.as_bytes()));
    // Change to the internal address is change, not a second payment.
    let change = paid.iter().find(|o| o.is_change).expect("change output");
    assert_eq!(change.value_zat, 124_990_000);
}

#[test]
fn nu6_3_payment_outputs_are_readable_but_need_two_randomizers() {
    let vault = fvk_from(&mut rand::rngs::OsRng);
    let review = inspect(&payment(&vault, true), &vault, Some(&vault));
    assert!(
        review.intent.unknown_outputs.is_empty(),
        "unreadable: {:?}",
        review.intent.unknown_outputs
    );
    let pay = review
        .intent
        .outputs
        .iter()
        .find(|o| o.value_zat > 0 && !o.is_change)
        .expect("payment output");
    assert_eq!(pay.pool, "ironwood");
    assert!(pay.memo_known);
    // The change output brings its own same-receiver spend of the vault, with
    // its own randomizer: one FROST session cannot sign both, so the single
    // randomizer rule refuses it (SECURITY_FOUNDATION.md, limits).
    assert!(review.spends.iter().filter(|s| s.ours).count() >= 2);
    assert!(review.single_alpha.is_none());
}

#[test]
fn without_the_vault_ovks_the_payment_is_refused() {
    let vault = fvk_from(&mut rand::rngs::OsRng);
    let bytes = payment(&vault, false);
    let address = vault.address_at(0u32, Scope::External).to_raw_address_bytes();
    let review = intent::inspect_pczt(&bytes, ak_of(&vault), Some(address)).expect("inspect");
    assert!(!review.intent.is_signable());

    // Another vault's keys cannot read it either.
    let other = fvk_from(&mut rand::rngs::OsRng);
    assert!(!inspect(&bytes, &vault, Some(&other)).intent.is_signable());
}
