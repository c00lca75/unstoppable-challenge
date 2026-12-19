//! Privacy of the signing request: the relay must only ever see ciphertext and
//! routing metadata, never the transaction.
#![cfg(feature = "wallet")]

use frost_core_prototype::distributed::{open_request_from_relay, seal_request_for_relay};

const PASS: &str = "request-privacy-room-passphrase";
const REQUEST: &str = "aa11aa11aa11aa11aa11aa11aa11aa11";

fn sample_plaintext() -> String {
    serde_json::json!({
        "v": 3,
        "pczt": "00ff".repeat(64),
        "intent_hash": "11".repeat(32),
        "message": "22".repeat(32),
        "alpha": "33".repeat(32),
        "roster_hash": "44".repeat(32),
        "threshold": 2,
        "max_signers": 3,
        // Strings that must never survive into the relay payload.
        "recipient": "u1abcdefghijklmnopqrstuvwxyz",
        "memo": "salary for November",
    })
    .to_string()
}

#[test]
fn sealed_request_hides_transaction_data_and_round_trips() {
    let plaintext = sample_plaintext();
    let sealed = seal_request_for_relay(PASS, REQUEST, plaintext.as_bytes()).expect("seal");

    for needle in ["pczt", "salary", "u1abcdef", "00ff"] {
        assert!(
            !sealed.contains(needle),
            "sealed relay payload leaked {needle:?}"
        );
    }

    let opened = open_request_from_relay(PASS, REQUEST, &sealed).expect("open");
    assert_eq!(opened, plaintext.as_bytes(), "round trip must be exact");
}

#[test]
fn tampered_ciphertext_is_refused() {
    let sealed =
        seal_request_for_relay(PASS, REQUEST, sample_plaintext().as_bytes()).expect("seal");
    let mut raw = hex::decode(&sealed).expect("hex");
    let last = raw.len() - 1;
    raw[last] ^= 0x01;
    assert!(
        open_request_from_relay(PASS, REQUEST, &hex::encode(raw)).is_err(),
        "a tampered ciphertext must fail AEAD"
    );
}

#[test]
fn ciphertext_is_bound_to_its_request_id() {
    let sealed =
        seal_request_for_relay(PASS, REQUEST, sample_plaintext().as_bytes()).expect("seal");
    assert!(
        open_request_from_relay(PASS, "bb22bb22bb22bb22bb22bb22bb22bb22", &sealed).is_err(),
        "a ciphertext must not be replayable under another request id"
    );
}

#[test]
fn ciphertext_is_bound_to_its_room() {
    let sealed =
        seal_request_for_relay(PASS, REQUEST, sample_plaintext().as_bytes()).expect("seal");
    assert!(
        open_request_from_relay("a-completely-different-room-passphrase", REQUEST, &sealed)
            .is_err(),
        "a ciphertext must not open under another room key"
    );
}

#[test]
fn short_or_empty_ciphertext_is_refused() {
    assert!(open_request_from_relay(PASS, REQUEST, "").is_err());
    assert!(open_request_from_relay(PASS, REQUEST, "00").is_err());
    assert!(open_request_from_relay(PASS, REQUEST, "zzzz").is_err());
}
