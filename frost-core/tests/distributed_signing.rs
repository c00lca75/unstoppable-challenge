//! A payment signed between devices over a real relay, end to end: roster
//! bootstrap and DKG, the initiator's request, the signer's own review of the
//! PCZT, its approval, and the aggregated signature.
#![cfg(feature = "wallet")]

mod common;

use std::sync::Arc;
use std::time::Duration;

use frost_core_prototype::distributed::{
    distributed_room_id, distributed_sign_commit, distributed_sign_peek,
    distributed_sign_start_pczt, distributed_vault_view, dkg_run_authenticated_bootstrap,
};
use frost_core_prototype::identity::identity_generate_in;
use frost_core_prototype::uniffi_api::Share;
use orchard::keys::FullViewingKey;

fn start_relay() -> String {
    let server = frost_core_prototype::relay::RelayServer::bind("127.0.0.1:0").expect("bind");
    let addr = server.local_addr().expect("addr");
    std::thread::spawn(move || server.run());
    addr.to_string()
}

#[test]
fn two_of_three_payment_is_reviewed_approved_and_signed() {
    let url = start_relay();
    let pass = "distributed-signing-room".to_string();
    let (max_signers, threshold) = (3u16, 2u16);

    let dirs: Vec<tempfile::TempDir> = (0..max_signers)
        .map(|_| tempfile::tempdir().expect("tempdir"))
        .collect();
    let state: Vec<String> = dirs
        .iter()
        .map(|d| d.path().to_string_lossy().to_string())
        .collect();
    let identities: Vec<_> = state
        .iter()
        .map(|s| identity_generate_in(s.clone()).expect("identity"))
        .collect();

    let handles: Vec<_> = (0..max_signers as usize)
        .map(|i| {
            let (url, pass, id, dir) = (url.clone(), pass.clone(), identities[i].clone(), state[i].clone());
            std::thread::spawn(move || {
                dkg_run_authenticated_bootstrap(i as u16 + 1, pass, url, max_signers, threshold, id, dir, 40)
            })
        })
        .collect();
    let shares: Vec<Arc<Share>> = handles
        .into_iter()
        .map(|h| h.join().expect("join").expect("dkg"))
        .collect();

    let room = distributed_room_id(pass.clone()).expect("room");
    let view = distributed_vault_view(shares[0].clone(), room).expect("vault view");
    let fvk_bytes: [u8; 96] = hex::decode(&view.fvk_hex).unwrap().try_into().unwrap();
    let fvk = FullViewingKey::from_bytes(&fvk_bytes).expect("fvk");
    let pczt = common::payment(&fvk, false);

    // Slot 1 waits for the request, reviews it, approves it.
    let signer = {
        let (url, pass, share, dir) = (url.clone(), pass.clone(), shares[0].clone(), state[0].clone());
        std::thread::spawn(move || {
            let req = distributed_sign_peek(1, pass.clone(), url.clone(), share.clone(), dir.clone(), 40)?;
            assert!(req.signable, "signer refused: {:?}", req.unknown_outputs);
            assert_eq!(req.initiator, 2);
            assert_eq!(req.amount_zat, 25_000_000);
            assert_eq!(req.memo, common::MEMO);
            assert!(req.outputs.iter().any(|o| o.is_change && o.value_zat == 124_990_000));
            distributed_sign_commit(1, pass, url, share, req.request_id, req.intent_hash_hex, dir, 40)
        })
    };
    // A signer only takes requests published after it joined.
    std::thread::sleep(Duration::from_secs(2));

    // Slot 2 built the payment and starts the session. Its own messages come
    // back from the relay; they must not abort the session.
    let signature = distributed_sign_start_pczt(
        2,
        pass,
        url,
        pczt,
        shares[1].clone(),
        identities[1].clone(),
        state[1].clone(),
        40,
        threshold,
    )
    .expect("initiator");
    assert_eq!(signature.len(), 128, "a 64-byte RedPallas signature");
    signer.join().expect("join signer").expect("signer");
}
