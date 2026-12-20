//! A PCZT that spends a note of a given vault, built with the same builder the
//! wallet uses (no chain needed: the note and its tree are made up).
#![allow(dead_code)]

use incrementalmerkletree::{Hashable, Level};
use orchard::keys::{FullViewingKey, Scope, SpendingKey};
use orchard::note::{Note, NoteVersion, RandomSeed, Rho};
use orchard::tree::{MerkleHashOrchard, MerklePath};
use orchard::value::NoteValue;
use rand::RngCore;
use rand10::rand_core::UnwrapErr;
use rand10::rngs::SysRng;
use zcash_primitives::transaction::builder::{BuildConfig, Builder, BundlePadding};
use zcash_primitives::transaction::fees::zip317::FeeRule;
use zcash_protocol::consensus::{BlockHeight, TEST_NETWORK};
use zcash_protocol::memo::MemoBytes;
use zcash_protocol::value::Zatoshis;

pub const MEMO: &str = "Invoice 42 - office rent";

pub fn fvk_from(rng: &mut impl RngCore) -> FullViewingKey {
    loop {
        let mut sk = [0u8; 32];
        rng.fill_bytes(&mut sk);
        if let Some(k) = Option::<SpendingKey>::from(SpendingKey::from_bytes(sk)) {
            return FullViewingKey::from(&k);
        }
    }
}

fn note_for(rng: &mut impl RngCore, fvk: &FullViewingKey, value: u64) -> Note {
    loop {
        let mut b = [0u8; 32];
        rng.fill_bytes(&mut b);
        b[31] &= 0x3f;
        let Some(rho) = Option::<Rho>::from(Rho::from_bytes(&b)) else { continue };
        rng.fill_bytes(&mut b);
        let Some(rseed) = Option::<RandomSeed>::from(RandomSeed::from_bytes(b, &rho)) else {
            continue;
        };
        let addr = fvk.address_at(0u32, Scope::External);
        if let Some(n) = Option::<Note>::from(Note::from_parts(
            addr,
            NoteValue::from_raw(value),
            rho,
            rseed,
            NoteVersion::V2,
        )) {
            return n;
        }
    }
}

/// A payment from the vault: one Orchard note spent, the recipient paid with
/// the external OVK, change to the vault's internal address under its internal
/// OVK (as the wallet does with `OvkPolicy::Sender`).
///
/// `nu6_3` builds it at a NU6.3+ height, where Orchard bundles disable
/// cross-address transfers: the recipient is paid in the Ironwood pool and the
/// change is a wallet-controlled change output. Otherwise it is a NU6.2-height
/// v5 transaction with both outputs in the Orchard bundle.
pub fn payment(vault: &FullViewingKey, nu6_3: bool) -> Vec<u8> {
    let mut rng = rand::rngs::OsRng;
    let note = note_for(&mut rng, vault, 150_000_000);
    let auth: [MerkleHashOrchard; 32] =
        core::array::from_fn(|i| MerkleHashOrchard::empty_root(Level::from(i as u8)));
    let path = MerklePath::from_parts(0, auth);
    let anchor = path.root(note.commitment().into());
    let recipient = fvk_from(&mut rng).address_at(0u32, Scope::External);

    let mut b = Builder::new(
        TEST_NETWORK,
        BlockHeight::from_u32(if nu6_3 { 4_765_400 } else { 4_100_000 }),
        BuildConfig::Standard {
            sapling_anchor: None,
            orchard_anchor: Some(anchor),
            ironwood_anchor: nu6_3.then(orchard::Anchor::empty_tree),
            orchard_padding: BundlePadding::DEFAULT,
            ironwood_padding: BundlePadding::DEFAULT,
        },
    );
    b.add_orchard_spend::<core::convert::Infallible>(vault.clone(), note, path)
        .unwrap();
    let memo = MemoBytes::from_bytes(MEMO.as_bytes()).unwrap();
    let pay = Zatoshis::const_from_u64(25_000_000);
    let ovk_ext = Some(vault.to_ovk(Scope::External));
    let ovk_int = Some(vault.to_ovk(Scope::Internal));
    let change_to = vault.address_at(0u32, Scope::Internal);
    if nu6_3 {
        b.add_ironwood_output::<core::convert::Infallible>(ovk_ext, recipient, pay, memo)
            .unwrap();
        b.add_orchard_change_output::<core::convert::Infallible>(
            vault.clone(),
            ovk_int,
            change_to,
            Zatoshis::const_from_u64(124_980_000),
            MemoBytes::empty(),
        )
        .unwrap();
    } else {
        b.add_orchard_output::<core::convert::Infallible>(ovk_ext, recipient, pay, memo)
            .unwrap();
        b.add_orchard_output::<core::convert::Infallible>(
            ovk_int,
            change_to,
            Zatoshis::const_from_u64(124_990_000),
            MemoBytes::empty(),
        )
        .unwrap();
    }
    let res = b
        .build_for_pczt(UnwrapErr(SysRng), &FeeRule::standard())
        .expect("build");
    let p = pczt::roles::creator::Creator::build_from_parts(res.pczt_parts).expect("creator");
    let p = pczt::roles::io_finalizer::IoFinalizer::new(p)
        .finalize_io(UnwrapErr(SysRng))
        .expect("io finalize");
    p.serialize().expect("serialize")
}

pub fn ak_of(fvk: &FullViewingKey) -> [u8; 32] {
    fvk.to_bytes()[..32].try_into().unwrap()
}

