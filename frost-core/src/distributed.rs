//! Route G: true distributed FROST — networked DKG and threshold signing.
//!
//! Threat model of the relay: it is a dumb, untrusted append-only message log.
//! It never sees the room passphrase, never sees a secret share in plaintext,
//! and never signs anything.
//!
//! - The room id and room key are derived locally from a shared passphrase with
//!   Argon2id. The relay only learns the room id.
//! - Each participant publishes an X25519 key sealed (XChaCha20-Poly1305) under
//!   the room key, so the relay cannot substitute keys (MITM).
//! - `frost-core` DKG round-2 packages contain **plaintext secret shares**, so
//!   every package is encrypted to its recipient with ECDH + HKDF-SHA256 +
//!   XChaCha20-Poly1305 before it touches the relay.
//! - Signing messages (commitments, signature shares) are public by design.

use std::collections::BTreeMap;
use std::io::{BufRead, BufReader, Write};
use std::net::{Shutdown, TcpStream};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, Receiver};
use std::sync::Arc;
use std::time::{Duration, Instant};

use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{XChaCha20Poly1305, XNonce};
use frost_core::keys::dkg;
use frost_core::Identifier;
use hkdf::Hkdf;
use rand::RngCore as _;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use x25519_dalek::{PublicKey as X25519Public, StaticSecret};

use crate::error::P;
use crate::identity::{Envelope, Identity, IdentityHandle};
use crate::intent;
use crate::request_guard::{RequestRecord, RequestStore};
use crate::roster::{self, Roster, RosterSlot};
use crate::roster_hello::{self, RosterHello};
use crate::uniffi_api::{FfiError, Session, Share, SignRequestView, Signer, VaultView};
use crate::vault::{build_vault, deterministic_viewing_material};

// ---------- room derivation ----------

/// 48 bytes: first 16 = public room id, last 32 = room key.
fn room_material(passphrase: &str) -> Result<([u8; 16], [u8; 32]), FfiError> {
    use argon2::{Algorithm, Argon2, Params, Version};
    let params = Params::new(19_456, 2, 1, Some(48)).map_err(|e| FfiError::Setup(e.to_string()))?;
    let argon = Argon2::new(Algorithm::Argon2id, Version::V0x13, params);
    let mut out = [0u8; 48];
    argon
        .hash_password_into(passphrase.as_bytes(), b"zkf-route-g-v1", &mut out)
        .map_err(|e| FfiError::Setup(e.to_string()))?;
    let mut id = [0u8; 16];
    id.copy_from_slice(&out[..16]);
    let mut key = [0u8; 32];
    key.copy_from_slice(&out[16..]);
    Ok((id, key))
}

/// Public room id for display/verification (does not reveal the passphrase).
#[uniffi::export]
pub fn distributed_room_id(passphrase: String) -> Result<String, FfiError> {
    Ok(hex::encode(room_material(&passphrase)?.0))
}

// ---------- relay client ----------

struct Relay {
    tx: TcpStream,
    ctl: TcpStream,
    rx: Receiver<Value>,
    room: String,
    participant: u16,
    closed: Arc<AtomicBool>,
    hello_last: u64,
}

impl Relay {
    fn connect(url: &str, room: &str, participant: u16) -> Result<Self, FfiError> {
        // Joining can race with the relay noticing that our previous connection
        // closed (for example right after a DKG). The relay refuses a slot that
        // is still connected, so retry briefly instead of failing the ceremony.
        let mut last: Option<FfiError> = None;
        for attempt in 0..4u64 {
            match Self::connect_once(url, room, participant) {
                Ok(relay) => return Ok(relay),
                Err(e) => {
                    let retry =
                        matches!(&e, FfiError::Network(m) if m.contains("already connected"));
                    last = Some(e);
                    if !retry {
                        break;
                    }
                    std::thread::sleep(Duration::from_millis(150 * (attempt + 1)));
                }
            }
        }
        Err(last.expect("at least one connection attempt"))
    }

    fn connect_once(url: &str, room: &str, participant: u16) -> Result<Self, FfiError> {
        let stream =
            TcpStream::connect(url).map_err(|e| FfiError::Network(format!("{url}: {e}")))?;
        stream.set_nodelay(true).ok();
        let read_stream = stream
            .try_clone()
            .map_err(|e| FfiError::Network(e.to_string()))?;
        let tx = stream
            .try_clone()
            .map_err(|e| FfiError::Network(e.to_string()))?;

        let (sender, rx) = mpsc::channel();
        let closed = Arc::new(AtomicBool::new(false));
        let closed_reader = closed.clone();
        std::thread::spawn(move || {
            let mut reader = BufReader::new(read_stream);
            let mut line = String::new();
            loop {
                line.clear();
                match reader.read_line(&mut line) {
                    Ok(0) => break,
                    Ok(_) => {
                        if closed_reader.load(Ordering::Relaxed) {
                            break;
                        }
                        if let Ok(v) = serde_json::from_str::<Value>(&line) {
                            if sender.send(v).is_err() {
                                break;
                            }
                        }
                    }
                    Err(_) => break,
                }
            }
        });

        let mut relay = Relay {
            tx,
            ctl: stream,
            rx,
            room: room.to_string(),
            participant,
            closed,
            hello_last: 0,
        };
        relay.write_json(&json!({
            "op": "join",
            "room": room,
            "participant": participant,
        }))?;
        let hello = relay
            .rx
            .recv_timeout(Duration::from_secs(10))
            .map_err(|_| FfiError::Network("relay did not answer join".into()))?;
        match hello["op"].as_str() {
            Some("hello") => {}
            Some("error") => {
                let reason = hello["reason"].as_str().unwrap_or("rejected");
                return Err(FfiError::Network(format!("relay refused join: {reason}")));
            }
            _ => return Err(FfiError::Network("unexpected relay greeting".into())),
        }
        relay.hello_last = hello["last"].as_u64().unwrap_or(0);
        Ok(relay)
    }

    fn write_json(&mut self, v: &Value) -> Result<(), FfiError> {
        writeln!(self.tx, "{v}").map_err(|e| FfiError::Network(e.to_string()))?;
        self.tx
            .flush()
            .map_err(|e| FfiError::Network(e.to_string()))
    }

    fn send(
        &mut self,
        kind: &str,
        to: Option<u16>,
        id: Option<&str>,
        payload: &str,
    ) -> Result<(), FfiError> {
        self.write_json(&json!({
            "op": "send",
            "kind": kind,
            "to": to,
            "id": id,
            "payload": payload,
        }))
    }

    /// Send an authenticated envelope: the relay only forwards it, but `from` is
    /// attributed by the relay and covered by the signature, so a peer (or the
    /// relay) cannot re-attribute it.
    fn send_envelope(&mut self, env: &crate::identity::Envelope) -> Result<(), FfiError> {
        self.write_json(&json!({
            "op": "send",
            "kind": env.kind,
            "to": env.to,
            "id": env.id,
            "payload": env.payload,
            "identity": env.identity,
            "sig": env.sig,
        }))
    }

    fn next(&self, deadline: Instant) -> Result<Value, FfiError> {
        let wait = deadline.saturating_duration_since(Instant::now());
        if wait.is_zero() {
            return Err(FfiError::Network(
                "relay timeout: not every participant joined".into(),
            ));
        }
        match self.rx.recv_timeout(wait) {
            Ok(v) => Ok(v),
            Err(mpsc::RecvTimeoutError::Timeout) => Err(FfiError::Network("relay timeout".into())),
            Err(mpsc::RecvTimeoutError::Disconnected) => {
                Err(FfiError::Network("relay connection closed".into()))
            }
        }
    }

    fn _room(&self) -> &str {
        &self.room
    }
    fn _participant(&self) -> u16 {
        self.participant
    }
}

impl Drop for Relay {
    fn drop(&mut self) {
        self.closed.store(true, Ordering::Relaxed);
        let _ = self.ctl.shutdown(Shutdown::Both);
    }
}

// ---------- transport crypto ----------

fn aead(key: &[u8; 32]) -> XChaCha20Poly1305 {
    XChaCha20Poly1305::new(key.into())
}

fn x25519_keypair() -> (StaticSecret, X25519Public) {
    let mut bytes = [0u8; 32];
    rand::rngs::OsRng.fill_bytes(&mut bytes);
    let secret = StaticSecret::from(bytes);
    let public = X25519Public::from(&secret);
    (secret, public)
}

/// Seal an X25519 public key under the room key, bound to sender + room.
fn seal_room_key(room_key: &[u8; 32], room: &str, participant: u16, pk: &X25519Public) -> String {
    let mut nonce = [0u8; 24];
    rand::rngs::OsRng.fill_bytes(&mut nonce);
    let aad = format!("{room}:{participant}:key").into_bytes();
    let ct = aead(room_key)
        .encrypt(
            XNonce::from_slice(&nonce),
            Payload {
                msg: pk.as_bytes(),
                aad: &aad,
            },
        )
        .expect("aead");
    let mut out = nonce.to_vec();
    out.extend_from_slice(&ct);
    hex::encode(out)
}

fn open_room_key(
    room_key: &[u8; 32],
    room: &str,
    participant: u16,
    sealed_hex: &str,
) -> Result<X25519Public, FfiError> {
    let raw = hex::decode(sealed_hex).map_err(|e| FfiError::Hex(e.to_string()))?;
    if raw.len() != 24 + 32 + 16 {
        return Err(FfiError::Setup("bad room-key message".into()));
    }
    let aad = format!("{room}:{participant}:key").into_bytes();
    let pt = aead(room_key)
        .decrypt(
            XNonce::from_slice(&raw[..24]),
            Payload {
                msg: &raw[24..],
                aad: &aad,
            },
        )
        .map_err(|_| FfiError::Setup("room-key authentication failed".into()))?;
    let bytes: [u8; 32] = pt
        .as_slice()
        .try_into()
        .map_err(|_| FfiError::Setup("bad x25519 key".into()))?;
    Ok(X25519Public::from(bytes))
}

fn p2_key(secret: &StaticSecret, peer: &X25519Public, room: &str, from: u16, to: u16) -> [u8; 32] {
    let shared = secret.diffie_hellman(peer);
    let hk = Hkdf::<Sha256>::new(Some(room.as_bytes()), shared.as_bytes());
    let mut key = [0u8; 32];
    hk.expand(
        &[
            &b"zkf-route-g-p2"[..],
            &from.to_be_bytes()[..],
            &to.to_be_bytes()[..],
        ]
        .concat(),
        &mut key,
    )
    .expect("hkdf");
    key
}

fn seal_p2(
    secret: &StaticSecret,
    peer: &X25519Public,
    room: &str,
    from: u16,
    to: u16,
    package: &[u8],
) -> String {
    let key = p2_key(secret, peer, room, from, to);
    let mut nonce = [0u8; 24];
    rand::rngs::OsRng.fill_bytes(&mut nonce);
    let aad = format!("{room}:{from}:{to}:p2").into_bytes();
    let ct = aead(&key)
        .encrypt(
            XNonce::from_slice(&nonce),
            Payload {
                msg: package,
                aad: &aad,
            },
        )
        .expect("aead");
    let mut out = nonce.to_vec();
    out.extend_from_slice(&ct);
    hex::encode(out)
}

fn open_p2(
    secret: &StaticSecret,
    peer: &X25519Public,
    room: &str,
    from: u16,
    to: u16,
    sealed_hex: &str,
) -> Result<dkg::round2::Package<P>, FfiError> {
    let pt = open_p2_raw(secret, peer, room, from, to, sealed_hex)?;
    dkg::round2::Package::<P>::deserialize(&pt).map_err(|e| FfiError::Frost(format!("p2: {e}")))
}

fn open_p2_raw(
    secret: &StaticSecret,
    peer: &X25519Public,
    room: &str,
    from: u16,
    to: u16,
    sealed_hex: &str,
) -> Result<Vec<u8>, FfiError> {
    let raw = hex::decode(sealed_hex).map_err(|e| FfiError::Hex(e.to_string()))?;
    if raw.len() < 24 + 16 {
        return Err(FfiError::Setup("bad p2 message".into()));
    }
    let key = p2_key(secret, peer, room, from, to);
    let aad = format!("{room}:{from}:{to}:p2").into_bytes();
    aead(&key)
        .decrypt(
            XNonce::from_slice(&raw[..24]),
            Payload {
                msg: &raw[24..],
                aad: &aad,
            },
        )
        .map_err(|_| FfiError::Setup("p2 decryption failed".into()))
}

// ---------- distributed DKG ----------

/// Run the 3-party, 2-of-3 DKG over the relay. Blocks until all three
/// participants have joined and completed the ceremony.
///
/// Returns the local participant's opaque [`Share`]. Only the local share ever
/// exists in this process; peers' shares are encrypted to this participant's
/// ephemeral X25519 key and never decrypted by anyone else.
///
/// **Legacy / unauthenticated:** messages carry no device identity and the
/// ceremony is not bound to a roster, so any peer in the room could take part
/// and a vault produced this way has no roster (the gated signing APIs will
/// refuse it). Use [`dkg_run_authenticated`] for anything but in-process tests.
#[uniffi::export]
pub fn dkg_run(
    participant: u16,
    room_passphrase: String,
    relay_url: String,
    timeout_secs: u64,
    max_signers: u16,
    threshold: u16,
) -> Result<Arc<Share>, FfiError> {
    if max_signers < 2 || max_signers > 8 {
        return Err(FfiError::Setup(
            "participants must be between 2 and 8".into(),
        ));
    }
    if threshold < 2 || threshold > max_signers {
        return Err(FfiError::Setup(
            "threshold must be between 2 and participants".into(),
        ));
    }
    if participant == 0 || participant > max_signers {
        return Err(FfiError::Setup(
            "participant is outside this vault's participant set".into(),
        ));
    }
    let (room_bytes, room_key) = room_material(&room_passphrase)?;
    let room = hex::encode(room_bytes);
    let id = Identifier::<P>::try_from(participant).map_err(|e| FfiError::Setup(e.to_string()))?;

    let (secret1, package1) =
        dkg::part1::<P, _>(id, max_signers, threshold, &mut rand::rngs::OsRng)
            .map_err(|e| FfiError::Frost(e.to_string()))?;
    let (xsk, xpk) = x25519_keypair();

    let mut relay = Relay::connect(&relay_url, &room, participant)?;
    relay.send(
        "key",
        None,
        None,
        &seal_room_key(&room_key, &room, participant, &xpk),
    )?;
    relay.send(
        "p1",
        None,
        None,
        &hex::encode(
            package1
                .serialize()
                .map_err(|e| FfiError::Frost(e.to_string()))?,
        ),
    )?;

    let deadline = Instant::now() + Duration::from_secs(timeout_secs.max(10));

    // Phase 1: every participant's key + round-1 package.
    let mut peer_keys: BTreeMap<u16, X25519Public> = BTreeMap::new();
    peer_keys.insert(participant, xpk);
    let mut p1s: BTreeMap<u16, dkg::round1::Package<P>> = BTreeMap::new();
    p1s.insert(participant, package1);

    while peer_keys.len() < max_signers as usize || p1s.len() < max_signers as usize {
        let m = relay.next(deadline)?;
        if m["op"].as_str() != Some("msg") {
            continue;
        }
        let from = m["from"].as_u64().unwrap_or(0) as u16;
        if from == participant || from == 0 {
            continue;
        }
        let kind = m["kind"].as_str().unwrap_or("");
        let payload = m["payload"].as_str().unwrap_or("");
        match kind {
            "key" => {
                peer_keys.insert(from, open_room_key(&room_key, &room, from, payload)?);
            }
            "p1" => {
                let bytes = hex::decode(payload).map_err(|e| FfiError::Hex(e.to_string()))?;
                let pkg = dkg::round1::Package::<P>::deserialize(&bytes)
                    .map_err(|e| FfiError::Frost(format!("p1: {e}")))?;
                p1s.insert(from, pkg);
            }
            _ => {}
        }
    }

    // Phase 2: round-2 packages, each encrypted to its recipient only.
    let others1: BTreeMap<Identifier<P>, dkg::round1::Package<P>> = p1s
        .iter()
        .filter(|(p, _)| **p != participant)
        .map(|(p, pkg)| {
            (
                Identifier::<P>::try_from(*p).expect("valid id"),
                pkg.clone(),
            )
        })
        .collect();
    let (secret2, out2) =
        dkg::part2::<P>(secret1, &others1).map_err(|e| FfiError::Frost(e.to_string()))?;
    for (recipient_id, pkg2) in out2 {
        let recipient = identifier_u16(&recipient_id)?;
        let peer = peer_keys
            .get(&recipient)
            .ok_or_else(|| FfiError::Setup("missing peer key".into()))?;
        let bytes = pkg2
            .serialize()
            .map_err(|e| FfiError::Frost(e.to_string()))?;
        relay.send(
            "p2",
            Some(recipient),
            None,
            &seal_p2(&xsk, peer, &room, participant, recipient, &bytes),
        )?;
    }

    let mut p2s: BTreeMap<u16, dkg::round2::Package<P>> = BTreeMap::new();
    while p2s.len() < (max_signers - 1) as usize {
        let m = relay.next(deadline)?;
        if m["op"].as_str() != Some("msg") {
            continue;
        }
        let from = m["from"].as_u64().unwrap_or(0) as u16;
        let to = m["to"].as_u64().unwrap_or(0) as u16;
        if from == participant || to != participant {
            continue;
        }
        if m["kind"].as_str() != Some("p2") {
            continue;
        }
        let payload = m["payload"].as_str().unwrap_or("");
        let peer = peer_keys
            .get(&from)
            .ok_or_else(|| FfiError::Setup("missing peer key".into()))?;
        let pkg = open_p2(&xsk, peer, &room, from, participant, payload)?;
        p2s.insert(from, pkg);
    }

    let received2: BTreeMap<Identifier<P>, dkg::round2::Package<P>> = p2s
        .iter()
        .map(|(p, pkg)| {
            (
                Identifier::<P>::try_from(*p).expect("valid id"),
                pkg.clone(),
            )
        })
        .collect();

    let (key_package, public) = dkg::part3::<P>(&secret2, &others1, &received2)
        .map_err(|e| FfiError::Frost(e.to_string()))?;
    let group_key = *public.verifying_key();
    Ok(Arc::new(Share::from_parts(key_package, public, group_key)))
}

fn identifier_u16(id: &Identifier<P>) -> Result<u16, FfiError> {
    let bytes = id.serialize();
    if bytes.len() >= 2 {
        Ok(u16::from_le_bytes([bytes[0], bytes[1]]))
    } else {
        Err(FfiError::Setup("bad identifier".into()))
    }
}

/// Deterministic Orchard viewing material for a distributed vault: every
/// participant derives the same FVK/UA from `ak` and the public room id.
#[uniffi::export]
pub fn distributed_vault_view(share: Arc<Share>, context: String) -> Result<VaultView, FfiError> {
    let ak_bytes = hex::decode(share.group_key_hex()).map_err(|e| FfiError::Hex(e.to_string()))?;
    let ak: [u8; 32] = ak_bytes
        .try_into()
        .map_err(|_| FfiError::Setup("bad ak".into()))?;
    let (nk, rivk) = deterministic_viewing_material(ak, context.as_bytes())
        .ok_or_else(|| FfiError::Setup("no deterministic viewing material".into()))?;
    let vault = build_vault(ak, nk, rivk).ok_or_else(|| FfiError::Setup("invalid FVK".into()))?;
    Ok(VaultView {
        fvk_hex: hex::encode(vault.fvk.to_bytes()),
        orchard_address_hex: hex::encode(vault.orchard_address),
    })
}

/// The vault's full viewing key, re-derived from the group key and the room
/// the roster was made in. It is used only when it yields the roster's own
/// address, so a roster from another derivation falls back to the strict
/// review (outputs it cannot read are refused).
fn vault_fvk(ak: [u8; 32], roster: &Roster) -> Option<orchard::keys::FullViewingKey> {
    let (nk, rivk) = deterministic_viewing_material(ak, roster.room_id.as_bytes())?;
    let vault = build_vault(ak, nk, rivk)?;
    (hex::encode(vault.orchard_address) == roster.orchard_address).then_some(vault.fvk)
}

/// SHA-256 of a text, used as a protocol test message (32-byte hex).
#[uniffi::export]
pub fn test_digest(text: String) -> String {
    hex::encode(Sha256::digest(text.as_bytes()))
}

// ---------- distributed signing ----------

/// A legacy (roster-less) signing request. The PCZT is mandatory and is
/// inspected by the signer before any nonce is created.
struct LegacySignRequest {
    id: String,
    message: String,
    alpha: String,
    pczt: Vec<u8>,
}

fn parse_req(m: &Value, room_key: &[u8; 32], room: &str) -> Result<LegacySignRequest, FfiError> {
    let id = m["id"].as_str().unwrap_or("").to_string();
    let payload = m["payload"].as_str().unwrap_or("");
    let p: Value =
        serde_json::from_str(payload).map_err(|e| FfiError::Network(format!("request: {e}")))?;

    // The request may be sealed with the room key (the private shape). A sealed
    // request is decrypted; a clear request is still accepted for compatibility,
    // but either way the PCZT must be present and is inspected by the caller.
    let inner: Value = if p["enc"].as_str().map(|s| !s.is_empty()).unwrap_or(false) {
        if id.is_empty() {
            return Err(FfiError::Setup("sealed request has no id".into()));
        }
        let plaintext = open_request_blob(room_key, room, &id, p["enc"].as_str().unwrap_or(""))?;
        serde_json::from_slice(&plaintext)
            .map_err(|e| FfiError::Network(format!("sealed request: {e}")))?
    } else {
        p
    };

    let pczt_hex = inner["pczt"].as_str().unwrap_or("");
    if pczt_hex.trim().is_empty() {
        return Err(FfiError::Identity(
            "refusing a signing request that carries no PCZT (blind signing); \
             use distributedSignPeek/distributedSignCommit"
                .into(),
        ));
    }
    let pczt = hex::decode(pczt_hex.trim()).map_err(|e| FfiError::Hex(format!("pczt: {e}")))?;
    let message = inner["message"].as_str().unwrap_or("").to_string();
    let alpha = inner["alpha"].as_str().unwrap_or("").to_string();
    if id.is_empty() || message.is_empty() || alpha.is_empty() {
        return Err(FfiError::Setup("malformed signing request".into()));
    }
    Ok(LegacySignRequest {
        id,
        message,
        alpha,
        pczt,
    })
}

/// Coordinator role: publish a signing request, contribute one signature share,
/// collect the second one, aggregate and verify. Blocks until another
/// participant responds (or the timeout expires).
///
/// **Legacy / unsafe:** this request carries only `message` and `alpha`, not the
/// PCZT, so a signer cannot inspect what it signs. Authenticated signers refuse
/// it. Use [`distributed_sign_start_pczt`] with peers on
/// [`distributed_sign_peek`] / [`distributed_sign_commit`].
#[uniffi::export]
pub fn distributed_sign_start(
    participant: u16,
    room_passphrase: String,
    relay_url: String,
    message_hex: String,
    alpha_hex: String,
    share: Arc<Share>,
    timeout_secs: u64,
    threshold: u16,
) -> Result<String, FfiError> {
    if threshold < 2 || threshold > 8 {
        return Err(FfiError::Setup("threshold must be between 2 and 8".into()));
    }
    let (room_bytes, _key) = room_material(&room_passphrase)?;
    let room = hex::encode(room_bytes);
    let id = Identifier::<P>::try_from(participant).map_err(|e| FfiError::Setup(e.to_string()))?;
    let mut relay = Relay::connect(&relay_url, &room, participant)?;

    let mut req = [0u8; 16];
    rand::rngs::OsRng.fill_bytes(&mut req);
    let req_id = hex::encode(req);

    let session = Session::new(message_hex.clone(), alpha_hex.clone(), share.clone())?;
    let signer = Signer::new(share.clone());
    let my_commit = signer.commit()?;

    relay.send(
        "sreq",
        None,
        Some(&req_id),
        &json!({
            "message": message_hex,
            "alpha": alpha_hex,
            "initiator": participant,
        })
        .to_string(),
    )?;
    relay.send("scommit", None, Some(&req_id), &hex::encode(&my_commit))?;

    let deadline = Instant::now() + Duration::from_secs(timeout_secs.max(10));
    let mut commits: BTreeMap<u16, Vec<u8>> = BTreeMap::new();
    commits.insert(participant, my_commit);

    while commits.len() < threshold as usize {
        let m = relay.next(deadline)?;
        if m["op"].as_str() != Some("msg")
            || m["kind"].as_str() != Some("scommit")
            || m["id"].as_str() != Some(req_id.as_str())
        {
            continue;
        }
        let from = m["from"].as_u64().unwrap_or(0) as u16;
        if from == participant || from == 0 {
            continue;
        }
        let bytes = hex::decode(m["payload"].as_str().unwrap_or(""))
            .map_err(|e| FfiError::Hex(e.to_string()))?;
        commits.insert(from, bytes);
    }

    let ids: Vec<u16> = commits.keys().copied().collect();
    let ordered: Vec<Vec<u8>> = ids.iter().map(|i| commits[i].clone()).collect();
    let pkg = session.build_package_with_ids(ids.clone(), ordered)?;
    relay.send("spkg", None, Some(&req_id), &hex::encode(&pkg))?;

    let my_share = signer.sign_with_alpha(pkg.clone(), alpha_hex.clone())?;
    relay.send("sshare", None, Some(&req_id), &hex::encode(&my_share))?;

    let mut shares: BTreeMap<u16, Vec<u8>> = BTreeMap::new();
    shares.insert(participant, my_share);
    while shares.len() < threshold as usize {
        let m = relay.next(deadline)?;
        if m["op"].as_str() != Some("msg")
            || m["kind"].as_str() != Some("sshare")
            || m["id"].as_str() != Some(req_id.as_str())
        {
            continue;
        }
        let from = m["from"].as_u64().unwrap_or(0) as u16;
        if from == participant || from == 0 {
            continue;
        }
        let bytes = hex::decode(m["payload"].as_str().unwrap_or(""))
            .map_err(|e| FfiError::Hex(e.to_string()))?;
        shares.insert(from, bytes);
    }

    let ordered_shares: Vec<Vec<u8>> = ids
        .iter()
        .map(|i| {
            shares
                .get(i)
                .cloned()
                .ok_or_else(|| FfiError::Setup("missing signature share".into()))
        })
        .collect::<Result<_, _>>()?;

    let sig = session.aggregate_with_ids(ids, pkg, ordered_shares)?;
    let rk = session.randomized_group_key_hex();
    if !session.verify_final(sig.clone(), rk)? {
        return Err(FfiError::Setup(
            "aggregated signature does not verify under rk".into(),
        ));
    }
    let _ = id;
    Ok(hex::encode(sig))
}

/// Signer role: wait for a signing request from another participant, inspect the
/// PCZT it carries, commit, sign and publish the signature share. Returns the
/// handled request id.
///
/// **Review-only legacy path** — no roster and no identity binding, but no blind
/// signing either: the request must carry a PCZT that the signer itself inspects.
/// The signer refuses unless all of the following hold:
///
/// * the PCZT parses and its intent is fully verifiable (no unknown outputs,
///   no redacted values, no foreign/keyless spends with value);
/// * the request `message` is that PCZT's shielded sighash;
/// * the request `alpha` is the randomizer shared by this vault's spends
///   (one FROST session per randomizer);
/// * the local share is for the requested participant slot;
/// * the received signing package signs exactly that sighash and only names
///   participants from this vault's public key package.
///
/// A request sealed with the room key (the private shape) is decrypted first;
/// a clear request is still accepted for compatibility, but its PCZT is inspected
/// exactly the same way.
///
/// Prefer [`distributed_sign_peek`] / [`distributed_sign_commit`], which add the
/// roster, identity binding and replay protection.
#[uniffi::export]
pub fn distributed_sign_participate(
    participant: u16,
    room_passphrase: String,
    relay_url: String,
    share: Arc<Share>,
    timeout_secs: u64,
) -> Result<String, FfiError> {
    let (room_bytes, room_key) = room_material(&room_passphrase)?;
    let room = hex::encode(room_bytes);
    let mut relay = Relay::connect(&relay_url, &room, participant)?;
    let deadline = Instant::now() + Duration::from_secs(timeout_secs.max(10));

    loop {
        let m = relay.next(deadline)?;
        if m["op"].as_str() != Some("msg") || m["kind"].as_str() != Some("sreq") {
            continue;
        }
        let seq = m["seq"].as_u64().unwrap_or(0);
        if seq <= relay.hello_last {
            // Stale request from an earlier session in this room; the signer
            // must be waiting before the initiator starts.
            continue;
        }
        let from = m["from"].as_u64().unwrap_or(0) as u16;
        if from == participant || from == 0 {
            continue;
        }
        let req = parse_req(&m, &room_key, &room)?;

        // The share must be for this slot and this vault.
        if share.slot()? != participant {
            return Err(FfiError::Identity(format!(
                "this share belongs to slot {}, not {participant}",
                share.slot()?
            )));
        }
        let ak = share.ak_bytes()?;

        // Independent review of the PCZT before any nonce exists.
        let review = intent::check_signing_request(&req.pczt, ak, &req.message, &req.alpha)?;
        let alpha = review
            .intent
            .single_own_spend_alpha(&review.spends)
            .ok_or_else(|| {
                FfiError::Approval(
                    "the PCZT has no spend of this vault, or its spends use different randomizers \
                     (one FROST session per randomizer)"
                        .into(),
                )
            })?;

        let signer = Signer::new(share.clone());
        let commit = signer.commit()?;
        relay.send("scommit", None, Some(&req.id), &hex::encode(&commit))?;

        // Wait for the package built from the collected commitments.
        let pkg = loop {
            let p = relay.next(deadline)?;
            if p["op"].as_str() == Some("msg")
                && p["kind"].as_str() == Some("spkg")
                && p["id"].as_str() == Some(req.id.as_str())
            {
                break hex::decode(p["payload"].as_str().unwrap_or(""))
                    .map_err(|e| FfiError::Hex(e.to_string()))?;
            }
        };

        // The package must sign the inspected sighash and name only participants
        // of this vault (a package for another vault is refused before signing).
        let parsed_pkg = frost_core::SigningPackage::<P>::deserialize(&pkg)
            .map_err(|e| FfiError::Frost(e.to_string()))?;
        if parsed_pkg.signing_commitments().len() < 2 {
            return Err(FfiError::Identity(
                "signing package has fewer commitments than a threshold of 2".into(),
            ));
        }
        for identifier in parsed_pkg.signing_commitments().keys() {
            if share
                .public_package()
                .verifying_shares()
                .get(identifier)
                .is_none()
            {
                return Err(FfiError::Identity(
                    "signing package names a participant that is not in this vault".into(),
                ));
            }
        }

        let share_sig =
            signer.sign_with_alpha_checked(pkg, hex::encode(alpha), req.message.clone())?;
        relay.send("sshare", None, Some(&req.id), &hex::encode(&share_sig))?;
        return Ok(req.id);
    }
}

// ============================================================================
// Authenticated distributed protocol (security foundation, Phase 1-3)
//
// Everything below assumes the relay is hostile:
//   - every message carries an Ed25519 identity envelope bound to
//     (room, kind, id, to, from, payload);
//   - every message is checked against the persisted vault roster, so a device
//     cannot act in somebody else's slot and one identity cannot hold two slots;
//   - DKG messages carry the ceremony id and the roster digest, so a message
//     from another ceremony (or from an older roster) is rejected;
//   - a signer inspects the PCZT itself and approves an intent hash it computed,
//     never a summary the coordinator sent;
//   - request ids and session ids are burned on disk before a signature share is
//     published, so replays and parallel double-commits fail closed, including
//     after a restart.
// ============================================================================

const REQUEST_VERSION: u64 = 3;
const REQUEST_PURPOSE: &str = "sign-request";
const DKG_MESSAGE_VERSION: u64 = 2;

fn check_params(max_signers: u16, threshold: u16, participant: u16) -> Result<(), FfiError> {
    if max_signers < 2 || max_signers > 8 {
        return Err(FfiError::Setup(
            "participants must be between 2 and 8".into(),
        ));
    }
    if threshold < 2 || threshold > max_signers {
        return Err(FfiError::Setup(
            "threshold must be between 2 and participants".into(),
        ));
    }
    if participant == 0 || participant > max_signers {
        return Err(FfiError::Setup(
            "participant is outside this vault's participant set".into(),
        ));
    }
    Ok(())
}

fn load_identity(state_dir: &str) -> Result<Identity, FfiError> {
    crate::identity::load(state_dir)
}

fn load_roster(state_dir: &str, room: &str) -> Result<Roster, FfiError> {
    Roster::load(state_dir, room)
}

fn bind_share_to_roster(
    share: &Share,
    roster: &Roster,
    participant: u16,
) -> Result<[u8; 32], FfiError> {
    let ak = share.ak_bytes()?;
    if hex::encode(ak) != roster.ak {
        return Err(FfiError::Identity(
            "this share does not belong to the roster of this vault".into(),
        ));
    }
    if share.slot()? != participant {
        return Err(FfiError::Identity(format!(
            "this share is for slot {}, not {participant}",
            share.slot()?
        )));
    }
    roster.verify_verifying_share(participant, &share.verifying_share_hex())?;
    Ok(ak)
}

fn send_signed(
    relay: &mut Relay,
    room: &str,
    me: &Identity,
    kind: &str,
    to: Option<u16>,
    id: Option<&str>,
    payload: &str,
) -> Result<(), FfiError> {
    let env = Envelope::new(
        room.to_string(),
        kind.to_string(),
        id.map(|s| s.to_string()),
        to,
        relay._participant(),
        payload.to_string(),
    )
    .sign(me);
    relay.send_envelope(&env)
}

/// Verify a peer envelope and its roster membership. Returns the envelope and the
/// signer's public key.
fn peer_envelope(
    room: &str,
    m: &Value,
    roster: &Roster,
    me: u16,
) -> Result<(Envelope, [u8; 32]), FfiError> {
    let env = Envelope::from_value(room, m)?;
    if env.from == 0 || env.from == me {
        return Err(FfiError::Identity(
            "envelope claims an invalid sender slot".into(),
        ));
    }
    if let Some(to) = env.to {
        if to != me {
            return Err(FfiError::Identity(format!(
                "envelope is addressed to slot {to}, this device is slot {me}"
            )));
        }
    }
    let public = env.verify()?;
    roster.verify_membership(env.from, &hex::encode(public))?;
    Ok((env, public))
}

// ---------- authenticated DKG ----------

/// DKG with authenticated, ceremony-scoped messages.
///
/// * the invite is signed by the inviter and binds vault id, room id, ceremony
///   id, slot, this device's identity, the full roster and an expiry;
/// * every `key`/`p1`/`p2` message carries an identity envelope and is checked
///   against the invite roster;
/// * `p1` messages carry the ceremony id and the roster digest;
/// * `p2` messages carry the ceremony id *inside* the AEAD ciphertext, so it
///   cannot be swapped in transit;
/// * duplicates (same slot, or one identity in two slots) abort the ceremony;
/// * the final transcript digest is stored with the roster.
#[uniffi::export]
pub fn dkg_run_authenticated(
    participant: u16,
    room_passphrase: String,
    relay_url: String,
    max_signers: u16,
    threshold: u16,
    identity_handle: Arc<IdentityHandle>,
    invite_json: String,
    timeout_secs: u64,
    state_dir: String,
) -> Result<Arc<Share>, FfiError> {
    check_params(max_signers, threshold, participant)?;

    let me = identity_handle.inner().clone();
    let (room_bytes, room_key) = room_material(&room_passphrase)?;
    let room = hex::encode(room_bytes);

    let invite = roster::Invite::parse(&invite_json)?;
    invite.validate_for(participant, &room, &me.public_hex())?;
    if invite.max_signers != max_signers || invite.threshold != threshold {
        return Err(FfiError::Identity(
            "invite parameters disagree with this ceremony".into(),
        ));
    }
    let roster_slots = invite.roster.clone();
    let roster_hash = roster::slot_roster_hash(&invite.ceremony_id, &roster_slots);
    let roster_hash_hex = hex::encode(roster_hash);
    let ceremony_id = invite.ceremony_id.clone();
    let vault_id = invite.vault_id.clone();
    // Roster view used to authorise every ceremony message. The group key and
    // address are not known yet; only the slot → identity bindings matter here.
    let invite_roster = Roster {
        v: roster::ROSTER_VERSION,
        vault_id: vault_id.clone(),
        room_id: room.clone(),
        ceremony_id: ceremony_id.clone(),
        ak: String::new(),
        orchard_address: String::new(),
        threshold,
        max_signers,
        transcript_hash: String::new(),
        slots: roster_slots.clone(),
    };

    let id = Identifier::<P>::try_from(participant).map_err(|e| FfiError::Setup(e.to_string()))?;
    let (secret1, package1) =
        dkg::part1::<P, _>(id, max_signers, threshold, &mut rand::rngs::OsRng)
            .map_err(|e| FfiError::Frost(e.to_string()))?;
    let p1_bytes = package1
        .serialize()
        .map_err(|e| FfiError::Frost(e.to_string()))?;
    let (xsk, xpk) = x25519_keypair();

    let mut relay = Relay::connect(&relay_url, &room, participant)?;
    send_signed(
        &mut relay,
        &room,
        &me,
        "key",
        None,
        None,
        &seal_room_key(&room_key, &room, participant, &xpk),
    )?;
    send_signed(
        &mut relay,
        &room,
        &me,
        "p1",
        None,
        None,
        &json!({
            "v": DKG_MESSAGE_VERSION,
            "ceremony_id": ceremony_id,
            "roster_hash": roster_hash_hex,
            "package": hex::encode(&p1_bytes),
        })
        .to_string(),
    )?;

    let deadline = Instant::now() + Duration::from_secs(timeout_secs.max(10));

    let mut peer_keys: BTreeMap<u16, X25519Public> = BTreeMap::new();
    peer_keys.insert(participant, xpk);
    let mut p1s: BTreeMap<u16, Vec<u8>> = BTreeMap::new();
    p1s.insert(participant, p1_bytes);
    let mut identities: BTreeMap<u16, String> = BTreeMap::new();
    identities.insert(participant, me.public_hex());

    while peer_keys.len() < max_signers as usize || p1s.len() < max_signers as usize {
        let m = relay.next(deadline)?;
        if m["op"].as_str() != Some("msg") {
            continue;
        }
        let from = m["from"].as_u64().unwrap_or(0) as u16;
        if from == participant || from == 0 {
            continue;
        }
        if from > max_signers {
            return Err(FfiError::Identity(format!(
                "slot {from} is outside the ceremony roster"
            )));
        }
        let (env, public) = peer_envelope(&room, &m, &invite_roster, participant)?;
        let pub_hex = hex::encode(public);
        if let Some(previous) = identities.get(&from) {
            if previous != &pub_hex {
                return Err(FfiError::Identity(format!(
                    "slot {from} changed identity during the ceremony"
                )));
            }
        }
        if let Some((other_slot, _)) = identities
            .iter()
            .find(|(slot, p)| *slot != &from && p.as_str() == pub_hex.as_str())
        {
            return Err(FfiError::Identity(format!(
                "one device identity appears in two slots ({other_slot} and {from})"
            )));
        }
        identities.insert(from, pub_hex);

        match env.kind.as_str() {
            "key" => {
                let pk = open_room_key(&room_key, &room, from, &env.payload)?;
                if let Some(previous) = peer_keys.get(&from) {
                    if previous.as_bytes() != pk.as_bytes() {
                        return Err(FfiError::Identity(format!(
                            "slot {from} sent two different transport keys"
                        )));
                    }
                }
                peer_keys.insert(from, pk);
            }
            "p1" => {
                let v: Value = serde_json::from_str(&env.payload)
                    .map_err(|e| FfiError::Network(format!("p1 payload: {e}")))?;
                if v["v"].as_u64() != Some(DKG_MESSAGE_VERSION) {
                    return Err(FfiError::Identity(
                        "p1 message has an unsupported version".into(),
                    ));
                }
                if v["ceremony_id"].as_str() != Some(ceremony_id.as_str()) {
                    return Err(FfiError::Identity(
                        "p1 message belongs to another DKG ceremony".into(),
                    ));
                }
                if v["roster_hash"].as_str() != Some(roster_hash_hex.as_str()) {
                    return Err(FfiError::Identity(
                        "p1 message was produced for a different roster".into(),
                    ));
                }
                let bytes = hex::decode(v["package"].as_str().unwrap_or(""))
                    .map_err(|e| FfiError::Hex(e.to_string()))?;
                dkg::round1::Package::<P>::deserialize(&bytes)
                    .map_err(|e| FfiError::Frost(format!("p1: {e}")))?;
                if let Some(previous) = p1s.get(&from) {
                    if previous != &bytes {
                        return Err(FfiError::Identity(format!(
                            "slot {from} sent two different round-1 packages"
                        )));
                    }
                }
                p1s.insert(from, bytes);
            }
            _ => {}
        }
    }

    if p1s.len() != max_signers as usize || peer_keys.len() != max_signers as usize {
        return Err(FfiError::Setup(
            "ceremony did not collect every participant".into(),
        ));
    }

    let transcript = roster::transcript_hash(&ceremony_id, &roster_hash, &p1s);

    let others1: BTreeMap<Identifier<P>, dkg::round1::Package<P>> = p1s
        .iter()
        .filter(|(p, _)| **p != participant)
        .map(|(p, bytes)| {
            let pkg = dkg::round1::Package::<P>::deserialize(bytes)
                .map_err(|e| FfiError::Frost(format!("p1: {e}")))?;
            Ok((
                Identifier::<P>::try_from(*p).map_err(|e| FfiError::Setup(e.to_string()))?,
                pkg,
            ))
        })
        .collect::<Result<_, FfiError>>()?;

    let (secret2, out2) =
        dkg::part2::<P>(secret1, &others1).map_err(|e| FfiError::Frost(e.to_string()))?;

    for (recipient_id, pkg2) in out2 {
        let recipient = identifier_u16(&recipient_id)?;
        let peer = peer_keys
            .get(&recipient)
            .ok_or_else(|| FfiError::Setup("missing peer key".into()))?;
        let inner = json!({
            "v": DKG_MESSAGE_VERSION,
            "ceremony_id": ceremony_id,
            "package": hex::encode(
                pkg2.serialize().map_err(|e| FfiError::Frost(e.to_string()))?
            ),
        })
        .to_string();
        let sealed = seal_p2(&xsk, peer, &room, participant, recipient, inner.as_bytes());
        send_signed(&mut relay, &room, &me, "p2", Some(recipient), None, &sealed)?;
    }

    let mut p2s: BTreeMap<u16, dkg::round2::Package<P>> = BTreeMap::new();
    while p2s.len() < (max_signers - 1) as usize {
        let m = relay.next(deadline)?;
        if m["op"].as_str() != Some("msg") {
            continue;
        }
        let from = m["from"].as_u64().unwrap_or(0) as u16;
        if from == participant || from == 0 {
            continue;
        }
        if m["kind"].as_str() != Some("p2") {
            continue;
        }
        let to = m["to"].as_u64().unwrap_or(0) as u16;
        if to != participant {
            continue;
        }
        let (env, _public) = peer_envelope(&room, &m, &invite_roster, participant)?;
        let peer = peer_keys
            .get(&from)
            .ok_or_else(|| FfiError::Setup("missing peer key".into()))?;
        let pt = open_p2_raw(&xsk, peer, &room, from, participant, &env.payload)?;
        let v: Value = serde_json::from_slice(&pt)
            .map_err(|e| FfiError::Network(format!("p2 payload: {e}")))?;
        if v["ceremony_id"].as_str() != Some(ceremony_id.as_str()) {
            return Err(FfiError::Identity(
                "p2 message belongs to another DKG ceremony (inside AEAD)".into(),
            ));
        }
        let bytes = hex::decode(v["package"].as_str().unwrap_or(""))
            .map_err(|e| FfiError::Hex(e.to_string()))?;
        let pkg = dkg::round2::Package::<P>::deserialize(&bytes)
            .map_err(|e| FfiError::Frost(format!("p2: {e}")))?;
        if p2s.contains_key(&from) {
            return Err(FfiError::Identity(format!(
                "slot {from} sent more than one round-2 package"
            )));
        }
        p2s.insert(from, pkg);
    }

    let received2: BTreeMap<Identifier<P>, dkg::round2::Package<P>> = p2s
        .iter()
        .map(|(p, pkg)| {
            Ok((
                Identifier::<P>::try_from(*p).map_err(|e| FfiError::Setup(e.to_string()))?,
                pkg.clone(),
            ))
        })
        .collect::<Result<_, FfiError>>()?;

    let (key_package, public) = dkg::part3::<P>(&secret2, &others1, &received2)
        .map_err(|e| FfiError::Frost(e.to_string()))?;
    let group_key = *public.verifying_key();

    let mut slots: Vec<RosterSlot> = Vec::new();
    for (identifier, verifying_share) in public.verifying_shares() {
        let slot = identifier_u16(identifier)?;
        let identity_pub = roster_slots
            .iter()
            .find(|s| s.slot == slot)
            .map(|s| s.identity_pub.clone())
            .ok_or_else(|| {
                FfiError::Identity(format!("DKG produced a share for unknown slot {slot}"))
            })?;
        slots.push(RosterSlot {
            slot,
            identity_pub,
            verifying_share: hex::encode(
                verifying_share
                    .serialize()
                    .map_err(|e| FfiError::Frost(e.to_string()))?,
            ),
        });
    }

    let share = Arc::new(Share::from_parts(key_package, public, group_key));
    let view = distributed_vault_view(share.clone(), room.clone())?;

    let roster = Roster {
        v: roster::ROSTER_VERSION,
        vault_id,
        room_id: room,
        ceremony_id,
        ak: share.group_key_hex(),
        orchard_address: view.orchard_address_hex,
        threshold,
        max_signers,
        transcript_hash: hex::encode(transcript),
        slots,
    };
    roster.save(&state_dir)?;
    Ok(share)
}

// ---------- signing request ----------

struct SignRequest {
    pczt: Vec<u8>,
    intent_hash: [u8; 32],
    sighash: [u8; 32],
    alpha: [u8; 32],
    session_id: [u8; 32],
    vault_ak: [u8; 32],
    threshold: u16,
    max_signers: u16,
    roster_hash: String,
    initiator: u16,
}

impl SignRequest {
    /// Payload published on the relay.
    ///
    /// Only routing fields stay in clear: the protocol version, the purpose,
    /// the initiator slot, the deterministic session id and one ciphertext.
    /// The transaction itself (PCZT bytes, intent hash, sighash, alpha, vault
    /// key, roster digest and thresholds) travels inside a single
    /// XChaCha20-Poly1305 ciphertext under the room key, bound by AEAD AAD to
    /// this room and this request id. The relay therefore never sees outputs,
    /// amounts, memos, nullifiers or viewing material.
    fn encrypted_payload(
        &self,
        room_key: &[u8; 32],
        room: &str,
        request_id: &str,
    ) -> Result<String, FfiError> {
        let inner = json!({
            "v": REQUEST_VERSION,
            "pczt": hex::encode(&self.pczt),
            "intent_hash": hex::encode(self.intent_hash),
            "message": hex::encode(self.sighash),
            "alpha": hex::encode(self.alpha),
            "vault_ak": hex::encode(self.vault_ak),
            "roster_hash": self.roster_hash,
            "threshold": self.threshold,
            "max_signers": self.max_signers,
        });
        let sealed = seal_request_blob(room_key, room, request_id, inner.to_string().as_bytes())?;
        Ok(json!({
            "v": REQUEST_VERSION,
            "purpose": REQUEST_PURPOSE,
            "initiator": self.initiator,
            "session_id": hex::encode(self.session_id),
            "enc": sealed,
        })
        .to_string())
    }

    /// Decrypt and parse a request. Refuses plaintext requests (no `enc`) and
    /// any AEAD failure, which covers a tampered ciphertext, a ciphertext from
    /// another request id and a ciphertext sealed under another room key.
    fn parse_encrypted(
        payload: &str,
        room_key: &[u8; 32],
        room: &str,
        request_id: &str,
    ) -> Result<Self, FfiError> {
        let p: Value = serde_json::from_str(payload)
            .map_err(|e| FfiError::Network(format!("signing request: {e}")))?;
        if p["v"].as_u64() != Some(REQUEST_VERSION)
            || p["purpose"].as_str() != Some(REQUEST_PURPOSE)
        {
            return Err(FfiError::Identity(
                "signing request has an unsupported version or carries no encrypted PCZT \
                 (plaintext signing requests are refused)"
                    .into(),
            ));
        }
        let sealed = p["enc"].as_str().unwrap_or("");
        if sealed.is_empty() {
            return Err(FfiError::Identity(
                "signing request carries no encrypted payload".into(),
            ));
        }
        let plaintext = open_request_blob(room_key, room, request_id, sealed)?;
        let inner: Value = serde_json::from_slice(&plaintext)
            .map_err(|e| FfiError::Network(format!("signing request plaintext: {e}")))?;
        if inner["v"].as_u64() != Some(REQUEST_VERSION) {
            return Err(FfiError::Identity(
                "encrypted signing request has an unsupported version".into(),
            ));
        }
        let arr = |key: &str| -> Result<[u8; 32], FfiError> {
            let raw = hex::decode(inner[key].as_str().unwrap_or(""))
                .map_err(|e| FfiError::Hex(format!("{key}: {e}")))?;
            raw.try_into()
                .map_err(|_| FfiError::Hex(format!("{key} must be 32 bytes")))
        };
        let pczt = hex::decode(inner["pczt"].as_str().unwrap_or(""))
            .map_err(|e| FfiError::Hex(format!("pczt: {e}")))?;
        if pczt.is_empty() {
            return Err(FfiError::Identity(
                "signing request carries no PCZT (blind signing refused)".into(),
            ));
        }
        Ok(SignRequest {
            pczt,
            intent_hash: arr("intent_hash")?,
            sighash: arr("message")?,
            alpha: arr("alpha")?,
            session_id: arr_from_value(&p, "session_id")?,
            vault_ak: arr("vault_ak")?,
            threshold: inner["threshold"].as_u64().unwrap_or(0) as u16,
            max_signers: inner["max_signers"].as_u64().unwrap_or(0) as u16,
            roster_hash: inner["roster_hash"].as_str().unwrap_or("").to_string(),
            initiator: p["initiator"].as_u64().unwrap_or(0) as u16,
        })
    }
}

fn arr_from_value(v: &Value, key: &str) -> Result<[u8; 32], FfiError> {
    let raw = hex::decode(v[key].as_str().unwrap_or(""))
        .map_err(|e| FfiError::Hex(format!("{key}: {e}")))?;
    raw.try_into()
        .map_err(|_| FfiError::Hex(format!("{key} must be 32 bytes")))
}

/// AEAD associated data: binds a sealed request to one kind, one room and one
/// request id, so a ciphertext cannot be moved to another request or replayed in
/// another room.
fn request_aad(room: &str, request_id: &str) -> Vec<u8> {
    format!("zkf-sreq-v1|sreq|{room}|{request_id}").into_bytes()
}

fn seal_request_blob(
    room_key: &[u8; 32],
    room: &str,
    request_id: &str,
    plaintext: &[u8],
) -> Result<String, FfiError> {
    let mut nonce = [0u8; 24];
    rand::rngs::OsRng.fill_bytes(&mut nonce);
    let aad = request_aad(room, request_id);
    let ciphertext = aead(room_key)
        .encrypt(
            XNonce::from_slice(&nonce),
            Payload {
                msg: plaintext,
                aad: &aad,
            },
        )
        .map_err(|_| FfiError::Setup("signing request encryption failed".into()))?;
    let mut out = nonce.to_vec();
    out.extend_from_slice(&ciphertext);
    Ok(hex::encode(out))
}

fn open_request_blob(
    room_key: &[u8; 32],
    room: &str,
    request_id: &str,
    sealed_hex: &str,
) -> Result<Vec<u8>, FfiError> {
    let raw = hex::decode(sealed_hex.trim()).map_err(|e| FfiError::Hex(e.to_string()))?;
    if raw.len() < 24 + 16 {
        return Err(FfiError::Setup(
            "malformed encrypted signing request".into(),
        ));
    }
    let aad = request_aad(room, request_id);
    aead(room_key)
        .decrypt(
            XNonce::from_slice(&raw[..24]),
            Payload {
                msg: &raw[24..],
                aad: &aad,
            },
        )
        .map_err(|_| {
            FfiError::Approval(
                "signing request could not be decrypted: wrong room, tampered ciphertext \
                 or a request id it was not sealed for"
                    .into(),
            )
        })
}

/// Seal a request payload with the room key derived from `room_passphrase`.
///
/// Exposed for tests and for any future legacy carrier of a PCZT; the live
/// request path uses the same construction with the already-derived room key.
/// Hex (not base64) is used to avoid a new dependency; the encoding carries the
/// same secrecy.
pub fn seal_request_for_relay(
    room_passphrase: &str,
    request_id: &str,
    plaintext: &[u8],
) -> Result<String, FfiError> {
    let (room_bytes, room_key) = room_material(room_passphrase)?;
    let room = hex::encode(room_bytes);
    seal_request_blob(&room_key, &room, request_id, plaintext)
}

/// Open a payload produced by [`seal_request_for_relay`].
pub fn open_request_from_relay(
    room_passphrase: &str,
    request_id: &str,
    sealed_hex: &str,
) -> Result<Vec<u8>, FfiError> {
    let (room_bytes, room_key) = room_material(room_passphrase)?;
    let room = hex::encode(room_bytes);
    open_request_blob(&room_key, &room, request_id, sealed_hex)
}

fn request_view(
    request_id: &str,
    request: &SignRequest,
    review: &intent::PcztReview,
) -> SignRequestView {
    let inner = crate::uniffi_api::signer_view(&review.intent, &review.spends);
    SignRequestView {
        request_id: request_id.to_string(),
        pczt: request.pczt.clone(),
        intent_hash_hex: hex::encode(request.intent_hash),
        initiator: request.initiator,
        threshold: request.threshold,
        session_id: hex::encode(request.session_id),
        vault_ak_hex: hex::encode(request.vault_ak),
        sighash_hex: inner.sighash_hex,
        summary: inner.summary,
        fee_zat: inner.fee_zat,
        amount_zat: inner.amount_zat,
        recipient: inner.recipient,
        memo: inner.memo,
        outputs: inner.outputs,
        unknown_outputs: inner.unknown_outputs,
        signable: inner.signable,
    }
}

/// Signer: wait for a signing request, verify and inspect it, and persist it for
/// `distributedSignCommit`. Nothing is signed here.
///
/// Refuses when: the envelope signature is missing/invalid; the sender is not in
/// the roster; the request is for another vault, roster, threshold or ceremony;
/// the coordinator's sighash/intent/alpha disagree with the PCZT; the PCZT has
/// unverifiable outputs; the request or session was seen before.
#[uniffi::export]
pub fn distributed_sign_peek(
    participant: u16,
    room_passphrase: String,
    relay_url: String,
    share: Arc<Share>,
    state_dir: String,
    timeout_secs: u64,
) -> Result<SignRequestView, FfiError> {
    let (room_bytes, room_key) = room_material(&room_passphrase)?;
    let room = hex::encode(room_bytes);
    let me = load_identity(&state_dir)?;
    let roster = load_roster(&state_dir, &room)?;
    roster.verify_membership(participant, &me.public_hex())?;
    let ak = bind_share_to_roster(&share, &roster, participant)?;

    // Drop stored PCZT payloads older than the retention window before touching
    // anything else; burn markers (request/session ids) are kept.
    let mut store = RequestStore::new(&state_dir, &room)?;
    store.sweep(unix_now())?;

    let mut relay = Relay::connect(&relay_url, &room, participant)?;
    let deadline = Instant::now() + Duration::from_secs(timeout_secs.max(10));
    let roster_hash_hex = roster.hash_hex();

    loop {
        let m = relay.next(deadline)?;
        if m["op"].as_str() != Some("msg") || m["kind"].as_str() != Some("sreq") {
            continue;
        }
        // Requests published before this connection existed are history, not an
        // invitation to sign now.
        if m["seq"].as_u64().unwrap_or(0) <= relay.hello_last {
            continue;
        }
        let from = m["from"].as_u64().unwrap_or(0) as u16;
        if from == participant || from == 0 {
            continue;
        }

        let (env, _public) = peer_envelope(&room, &m, &roster, participant)?;
        let request_id = env
            .id
            .clone()
            .ok_or_else(|| FfiError::Identity("signing request has no request id".into()))?;
        let request = SignRequest::parse_encrypted(&env.payload, &room_key, &room, &request_id)?;

        if request.initiator != from {
            return Err(FfiError::Identity(
                "signing request initiator does not match the envelope sender".into(),
            ));
        }
        if request.roster_hash != roster_hash_hex {
            return Err(FfiError::Identity(
                "signing request was made for a different vault roster".into(),
            ));
        }
        if request.vault_ak != ak {
            return Err(FfiError::Approval(
                "signing request is for another vault's key".into(),
            ));
        }
        if request.threshold != roster.threshold || request.max_signers != roster.max_signers {
            return Err(FfiError::Identity(
                "signing request protocol parameters differ from the roster".into(),
            ));
        }

        // Independent inspection of the PCZT the coordinator sent.
        let review = intent::inspect_pczt_for_vault(
            &request.pczt,
            ak,
            Some(roster.vault_address_bytes()?),
            vault_fvk(ak, &roster).as_ref(),
        )?;
        if review.intent.sighash != request.sighash {
            return Err(FfiError::Approval(format!(
                "coordinator sighash {} does not match the PCZT sighash {}",
                hex::encode(request.sighash),
                hex::encode(review.intent.sighash)
            )));
        }
        if review.intent.hash() != request.intent_hash {
            return Err(FfiError::Approval(
                "coordinator intent hash does not match the PCZT".into(),
            ));
        }
        if !review.intent.is_signable() {
            return Err(FfiError::Approval(format!(
                "refusing to sign: {}",
                review.intent.unknown_outputs.join("; ")
            )));
        }
        let alpha = review.single_alpha.ok_or_else(|| {
            FfiError::Approval(
                "the PCZT has no spend of this vault, or its spends use different randomizers \
                 (one FROST session per randomizer)"
                    .into(),
            )
        })?;
        if alpha != request.alpha {
            return Err(FfiError::Approval(
                "coordinator alpha does not match the PCZT randomizer".into(),
            ));
        }
        if review.intent.session_id(&alpha) != request.session_id {
            return Err(FfiError::Approval(
                "signing session id does not match the inspected PCZT".into(),
            ));
        }

        if store.session_seen(&hex::encode(request.session_id)) {
            return Err(FfiError::Replay(
                "this signing package was already signed by this device".into(),
            ));
        }
        let record = RequestRecord::new(
            &room,
            &request_id,
            &hex::encode(request.session_id),
            &hex::encode(request.intent_hash),
            &hex::encode(request.sighash),
            &hex::encode(request.vault_ak),
            participant,
            request.initiator,
            request.pczt.clone(),
        );
        store.claim(&record)?;

        return Ok(request_view(&request_id, &request, &review));
    }
}

/// Signer: sign the request that was inspected by `distributedSignPeek`, but only
/// if the approved intent hash is the one that was shown and the PCZT on disk
/// still hashes to it. Publishes one signature share and burns the request and
/// the session on disk before doing so.
#[uniffi::export]
pub fn distributed_sign_commit(
    participant: u16,
    room_passphrase: String,
    relay_url: String,
    share: Arc<Share>,
    request_id: String,
    approved_intent_hash_hex: String,
    state_dir: String,
    timeout_secs: u64,
) -> Result<String, FfiError> {
    let (room_bytes, _key) = room_material(&room_passphrase)?;
    let room = hex::encode(room_bytes);
    let me = load_identity(&state_dir)?;
    let roster = load_roster(&state_dir, &room)?;
    roster.verify_membership(participant, &me.public_hex())?;
    let ak = bind_share_to_roster(&share, &roster, participant)?;

    let mut store = RequestStore::new(&state_dir, &room)?;
    let record = store.load(&request_id)?;
    if record.participant != participant {
        return Err(FfiError::State(
            "this request was inspected by a different participant slot".into(),
        ));
    }
    if record.state != crate::request_guard::STATE_PEEKED {
        return Err(FfiError::Replay(format!(
            "request {request_id} is already {}",
            record.state
        )));
    }
    if record.pczt.is_empty() {
        return Err(FfiError::Approval(
            "the stored request payload expired or was erased; inspect the transaction again \
             with distributedSignPeek"
                .into(),
        ));
    }
    let approved = approved_intent_hash_hex.trim().to_lowercase();
    if approved != record.intent_hash_hex {
        return Err(FfiError::Approval(format!(
            "approved intent {} does not match the inspected intent {} \
             (the transaction changed after approval)",
            approved, record.intent_hash_hex
        )));
    }
    if store.session_seen(&record.session_id) {
        return Err(FfiError::Replay(
            "this signing package was already signed by this device".into(),
        ));
    }

    // Re-inspect the stored bytes: never trust the state file more than the PCZT.
    let review = intent::inspect_pczt_for_vault(
        &record.pczt,
        ak,
        Some(roster.vault_address_bytes()?),
        vault_fvk(ak, &roster).as_ref(),
    )?;
    if hex::encode(review.intent.hash()) != record.intent_hash_hex
        || hex::encode(review.intent.sighash) != record.sighash_hex
    {
        return Err(FfiError::Approval(
            "the stored PCZT no longer matches the inspected intent".into(),
        ));
    }
    if !review.intent.is_signable() {
        return Err(FfiError::Approval(format!(
            "refusing to sign: {}",
            review.intent.unknown_outputs.join("; ")
        )));
    }
    let alpha = review.single_alpha.ok_or_else(|| {
        FfiError::Approval(
            "the PCZT has no spend of this vault, or its spends use different randomizers".into(),
        )
    })?;
    if hex::encode(review.intent.session_id(&alpha)) != record.session_id {
        return Err(FfiError::Approval(
            "signing session id no longer matches the inspected PCZT".into(),
        ));
    }

    let mut relay = Relay::connect(&relay_url, &room, participant)?;
    let deadline = Instant::now() + Duration::from_secs(timeout_secs.max(10));

    let signer = Signer::new(share.clone());
    let my_commit = signer.commit()?;
    send_signed(
        &mut relay,
        &room,
        &me,
        "scommit",
        None,
        Some(request_id.as_str()),
        &hex::encode(&my_commit),
    )?;

    let pkg_bytes = loop {
        let m = relay.next(deadline)?;
        if m["op"].as_str() != Some("msg")
            || m["kind"].as_str() != Some("spkg")
            || m["id"].as_str() != Some(request_id.as_str())
        {
            continue;
        }
        let (env, _public) = peer_envelope(&room, &m, &roster, participant)?;
        if env.from != record.initiator {
            return Err(FfiError::Identity(
                "signing package came from a participant that is not the initiator".into(),
            ));
        }
        break hex::decode(env.payload).map_err(|e| FfiError::Hex(e.to_string()))?;
    };

    // Verify the package *before* consuming the one-shot nonces.
    let pkg = frost_core::SigningPackage::<P>::deserialize(&pkg_bytes)
        .map_err(|e| FfiError::Frost(e.to_string()))?;
    if pkg.message().as_slice()
        != hex::decode(&record.sighash_hex)
            .map_err(|e| FfiError::Hex(e.to_string()))?
            .as_slice()
    {
        return Err(FfiError::Approval(format!(
            "signing package message {} does not match the inspected sighash {}",
            hex::encode(pkg.message()),
            record.sighash_hex
        )));
    }
    let commitments = pkg.signing_commitments();
    if commitments.len() < roster.threshold as usize {
        return Err(FfiError::Identity(
            "signing package has fewer commitments than the threshold".into(),
        ));
    }
    if commitments.len() > roster.max_signers as usize {
        return Err(FfiError::Identity(
            "signing package has more commitments than the roster".into(),
        ));
    }
    for identifier in commitments.keys() {
        let slot = identifier_u16(identifier)?;
        if roster.identity_of(slot).is_none() {
            return Err(FfiError::Identity(format!(
                "signing package includes slot {slot}, which is not in the roster"
            )));
        }
    }

    let share_sig = signer.sign_with_alpha_checked(
        pkg_bytes,
        hex::encode(alpha),
        record.sighash_hex.clone(),
    )?;

    // Burn the request + package before the share leaves the device.
    store.mark_committed(&record)?;

    send_signed(
        &mut relay,
        &room,
        &me,
        "sshare",
        None,
        Some(request_id.as_str()),
        &hex::encode(&share_sig),
    )?;
    Ok(request_id)
}

/// Signer: refuse a request and tell the initiator why. The session id is not
/// burned, so the same transaction may be inspected again later.
#[uniffi::export]
pub fn distributed_sign_reject(
    participant: u16,
    room_passphrase: String,
    relay_url: String,
    request_id: String,
    reason: String,
    state_dir: String,
) -> Result<(), FfiError> {
    let (room_bytes, _key) = room_material(&room_passphrase)?;
    let room = hex::encode(room_bytes);
    let me = load_identity(&state_dir)?;
    let roster = load_roster(&state_dir, &room)?;
    roster.verify_membership(participant, &me.public_hex())?;

    let mut store = RequestStore::new(&state_dir, &room)?;
    let record = store.load(&request_id)?;
    if record.participant != participant {
        return Err(FfiError::State(
            "this request was inspected by a different participant slot".into(),
        ));
    }
    store.mark_rejected(&record, &reason)?;

    let mut relay = Relay::connect(&relay_url, &room, participant)?;
    send_signed(
        &mut relay,
        &room,
        &me,
        "sreject",
        None,
        Some(request_id.as_str()),
        &json!({ "reason": reason, "participant": participant }).to_string(),
    )?;
    Ok(())
}

/// Coordinator: publish an inspected PCZT as an authenticated signing request,
/// contribute one share, collect the other, aggregate and verify.
///
/// The published request keeps only the routing fields in clear (version,
/// purpose, initiator, session id). The PCZT, the locally computed intent hash,
/// the sighash, the alpha, the vault key, the roster digest and the thresholds
/// travel inside one XChaCha20-Poly1305 ciphertext under the room key, bound by
/// AEAD associated data to this request id and room. The relay never sees the
/// transaction; each signer decrypts it and verifies all of it independently.
#[uniffi::export]
pub fn distributed_sign_start_pczt(
    participant: u16,
    room_passphrase: String,
    relay_url: String,
    pczt_bytes: Vec<u8>,
    share: Arc<Share>,
    identity_handle: Arc<IdentityHandle>,
    state_dir: String,
    timeout_secs: u64,
    threshold: u16,
) -> Result<String, FfiError> {
    let (room_bytes, room_key) = room_material(&room_passphrase)?;
    let room = hex::encode(room_bytes);
    let me = identity_handle.inner().clone();
    let roster = load_roster(&state_dir, &room)?;
    let me_hex = me.public_hex();
    if roster.identity_of(participant) != Some(me_hex.as_str()) {
        return Err(FfiError::Identity(
            "this device identity is not bound to the requested slot".into(),
        ));
    }
    let ak = bind_share_to_roster(&share, &roster, participant)?;
    if threshold != roster.threshold {
        return Err(FfiError::Identity(
            "threshold does not match the vault roster".into(),
        ));
    }

    let review = intent::inspect_pczt_for_vault(
        &pczt_bytes,
        ak,
        Some(roster.vault_address_bytes()?),
        vault_fvk(ak, &roster).as_ref(),
    )?;
    if !review.intent.is_signable() {
        return Err(FfiError::Approval(format!(
            "refusing to start a signing session: {}",
            review.intent.unknown_outputs.join("; ")
        )));
    }
    let alpha = review.single_alpha.ok_or_else(|| {
        FfiError::Approval(
            "the PCZT has no spend of this vault, or its spends use different randomizers".into(),
        )
    })?;
    let request = SignRequest {
        pczt: pczt_bytes,
        intent_hash: review.intent.hash(),
        sighash: review.intent.sighash,
        alpha,
        session_id: review.intent.session_id(&alpha),
        vault_ak: ak,
        threshold: roster.threshold,
        max_signers: roster.max_signers,
        roster_hash: roster.hash_hex(),
        initiator: participant,
    };

    let mut req_id_bytes = [0u8; 16];
    rand::rngs::OsRng.fill_bytes(&mut req_id_bytes);
    let request_id = hex::encode(req_id_bytes);

    let mut store = RequestStore::new(&state_dir, &room)?;
    let record = RequestRecord::new(
        &room,
        &request_id,
        &hex::encode(request.session_id),
        &hex::encode(request.intent_hash),
        &hex::encode(request.sighash),
        &hex::encode(request.vault_ak),
        participant,
        participant,
        request.pczt.clone(),
    );
    store.claim(&record)?;

    let mut relay = Relay::connect(&relay_url, &room, participant)?;
    let sealed_request = request.encrypted_payload(&room_key, &room, &request_id)?;
    send_signed(
        &mut relay,
        &room,
        &me,
        "sreq",
        None,
        Some(request_id.as_str()),
        &sealed_request,
    )?;

    let signer = Signer::new(share.clone());
    let my_commit = signer.commit()?;
    send_signed(
        &mut relay,
        &room,
        &me,
        "scommit",
        None,
        Some(request_id.as_str()),
        &hex::encode(&my_commit),
    )?;

    let deadline = Instant::now() + Duration::from_secs(timeout_secs.max(10));
    let mut commits: BTreeMap<u16, Vec<u8>> = BTreeMap::new();
    commits.insert(participant, my_commit);
    while commits.len() < threshold as usize {
        let m = relay.next(deadline)?;
        // The relay echoes this device's own messages back to it.
        if m["from"].as_u64() == Some(u64::from(participant)) {
            continue;
        }
        if m["op"].as_str() != Some("msg") {
            continue;
        }
        if m["kind"].as_str() == Some("sreject") && m["id"].as_str() == Some(request_id.as_str()) {
            let (env, _public) = peer_envelope(&room, &m, &roster, participant)?;
            let reason = serde_json::from_str::<Value>(&env.payload)
                .ok()
                .and_then(|v| v["reason"].as_str().map(|s| s.to_string()))
                .unwrap_or_default();
            return Err(FfiError::Approval(format!(
                "slot {} rejected this signing request: {reason}",
                env.from
            )));
        }
        if m["kind"].as_str() != Some("scommit") || m["id"].as_str() != Some(request_id.as_str()) {
            continue;
        }
        let (env, _public) = peer_envelope(&room, &m, &roster, participant)?;
        let bytes = hex::decode(env.payload).map_err(|e| FfiError::Hex(e.to_string()))?;
        if let Some(previous) = commits.get(&env.from) {
            if previous != &bytes {
                return Err(FfiError::Identity(format!(
                    "slot {} sent two different commitments",
                    env.from
                )));
            }
        }
        commits.insert(env.from, bytes);
    }

    let ids: Vec<u16> = commits.keys().copied().collect();
    let ordered: Vec<Vec<u8>> = ids.iter().map(|i| commits[i].clone()).collect();
    let session = Session::new(
        hex::encode(request.sighash),
        hex::encode(request.alpha),
        share.clone(),
    )?;
    let pkg = session.build_package_with_ids(ids.clone(), ordered)?;
    send_signed(
        &mut relay,
        &room,
        &me,
        "spkg",
        None,
        Some(request_id.as_str()),
        &hex::encode(&pkg),
    )?;

    let my_share = signer.sign_with_alpha_checked(
        pkg.clone(),
        hex::encode(request.alpha),
        hex::encode(request.sighash),
    )?;

    let mut shares: BTreeMap<u16, Vec<u8>> = BTreeMap::new();
    shares.insert(participant, my_share);
    while shares.len() < threshold as usize {
        let m = relay.next(deadline)?;
        // The relay echoes this device's own messages back to it.
        if m["from"].as_u64() == Some(u64::from(participant)) {
            continue;
        }
        if m["op"].as_str() != Some("msg")
            || m["kind"].as_str() != Some("sshare")
            || m["id"].as_str() != Some(request_id.as_str())
        {
            continue;
        }
        let (env, _public) = peer_envelope(&room, &m, &roster, participant)?;
        let bytes = hex::decode(env.payload).map_err(|e| FfiError::Hex(e.to_string()))?;
        shares.insert(env.from, bytes);
    }

    let ordered_shares: Vec<Vec<u8>> = ids
        .iter()
        .map(|i| {
            shares
                .get(i)
                .cloned()
                .ok_or_else(|| FfiError::Setup("missing signature share".into()))
        })
        .collect::<Result<_, _>>()?;

    let sig = session.aggregate_with_ids(ids, pkg, ordered_shares)?;
    let rk = session.randomized_group_key_hex();
    if !session.verify_final(sig.clone(), rk)? {
        return Err(FfiError::Setup(
            "aggregated signature does not verify under rk".into(),
        ));
    }
    store.mark_committed(&record)?;
    Ok(hex::encode(sig))
}

// ============================================================================
// Roster bootstrap, adoption and inspection
//
// The gated signing path needs a persisted roster. Two ways to get one without
// weakening peek/commit:
//
//   * `dkg_run_authenticated_bootstrap` — a new vault: devices exchange signed
//     roster hellos, every device derives the same slot -> identity roster, then
//     the normal authenticated DKG runs and stores the roster with verifying
//     shares and the transcript digest.
//   * `roster_adopt` — a vault created before rosters existed (the funded demo
//     vault): devices exchange signed hellos that also carry the group key and
//     their verifying share, and the roster is reconstructed from the public key
//     package. Existing bindings are never changed; missing slots may be added.
//
// Slot *allocation* is social in both cases: the cryptography binds a slot to one
// identity and makes the binding visible as a fingerprint, it does not decide who
// deserves which slot. Compare fingerprints out of band.
// ============================================================================

fn unix_now() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

/// Collect validated roster hellos from the *other* participants until
/// `target` distinct slots are known. Our own hello is never returned (the
/// relay echo is skipped in `RosterHello::from_message`), so callers count
/// themselves out: `target` and `quorum` are numbers of other devices.
///
/// `quorum` allows stopping early once that many slots are known and a short
/// settle window has passed (adoption); `None` means "wait for all `target`
/// slots" (bootstrap, where the DKG cannot run with a partial roster).
fn collect_roster_hellos(
    relay: &mut Relay,
    room: &str,
    me: u16,
    purpose: &str,
    ceremony_id: &str,
    max_signers: u16,
    target: usize,
    quorum: Option<u16>,
    deadline: Instant,
) -> Result<BTreeMap<u16, RosterHello>, FfiError> {
    let mut hellos: BTreeMap<u16, RosterHello> = BTreeMap::new();
    let mut settle_at: Option<Instant> = None;

    loop {
        if hellos.len() >= target {
            break;
        }
        if let (Some(q), Some(settle)) = (quorum, settle_at) {
            if hellos.len() >= q as usize && Instant::now() >= settle {
                break;
            }
        }
        if Instant::now() >= deadline {
            break;
        }

        let mut until = deadline;
        if let (Some(q), Some(settle)) = (quorum, settle_at) {
            if hellos.len() >= q as usize {
                until = until.min(settle);
            }
        }

        match relay.next(until) {
            Ok(m) => {
                let Some((slot, hello)) =
                    RosterHello::from_message(room, &m, me, purpose, ceremony_id, max_signers)?
                else {
                    continue;
                };
                let Some(previous) = hellos.get(&slot).cloned() else {
                    let mut bindings: BTreeMap<u16, String> = BTreeMap::new();
                    for (s, h) in &hellos {
                        bindings.insert(*s, h.identity_pub.clone());
                    }
                    roster_hello::check_binding(&bindings, slot, &hello.identity_pub)?;
                    hellos.insert(slot, hello);
                    if let Some(q) = quorum {
                        if hellos.len() >= q as usize && settle_at.is_none() {
                            settle_at = Some(
                                Instant::now()
                                    + Duration::from_millis(roster_hello::ADOPT_SETTLE_MILLIS),
                            );
                        }
                    }
                    continue;
                };
                // A repeated hello for a slot must be identical; anything else
                // is a claim conflict (duplicate slot / changed identity).
                if previous.identity_pub != hello.identity_pub {
                    return Err(FfiError::Identity(format!(
                        "slot {slot} sent two different roster hellos"
                    )));
                }
            }
            Err(e) => {
                // A closed relay produces an immediate error: stop rather than
                // spin until the deadline. A timeout just re-evaluates the count.
                let timeout = matches!(&e, FfiError::Network(m) if m.contains("timeout"));
                if !timeout {
                    break;
                }
                if Instant::now() < deadline {
                    continue;
                }
                break;
            }
        }
    }

    Ok(hellos)
}

/// Create a **new** vault with an authenticated roster but without a pre-shared
/// invite.
///
/// Every participant publishes a signed roster hello (`slot`, `identity_pub`)
/// bound to the room id and to a ceremony id derived from the room and the
/// ceremony parameters. Duplicate slots, one identity in two slots and hellos
/// from another room/ceremony are rejected. When all `max_signers` slots are
/// present the normal authenticated DKG runs; it persists the roster (slot ->
/// identity, verifying shares) and the transcript digest.
///
/// **Trust model:** this authenticates each slot to a device identity, but it
/// does **not** prevent one person from occupying two slots (the relay cannot
/// forbid it and nothing proves "one person, one device"). Slot allocation is a
/// social decision; compare the identity fingerprints shown by `roster_state`
/// out of band before funding the vault. A ceremony is identified by the room
/// and its parameters, so restarting with a *different* device set requires a new
/// room passphrase (or an explicit state wipe).
#[uniffi::export]
pub fn dkg_run_authenticated_bootstrap(
    participant: u16,
    room_passphrase: String,
    relay_url: String,
    max_signers: u16,
    threshold: u16,
    identity_handle: Arc<IdentityHandle>,
    state_dir: String,
    timeout_secs: u64,
) -> Result<Arc<Share>, FfiError> {
    check_params(max_signers, threshold, participant)?;

    let me = identity_handle.inner().clone();
    let (room_bytes, _key) = room_material(&room_passphrase)?;
    let room = hex::encode(room_bytes);
    let ceremony_id = roster_hello::bootstrap_ceremony_id(&room, max_signers, threshold);

    let mut relay = Relay::connect(&relay_url, &room, participant)?;
    let mut hello = RosterHello::new(
        roster_hello::PURPOSE_BOOTSTRAP,
        &ceremony_id,
        &room,
        participant,
        &me,
        None,
        None,
    );
    hello.seal(&me);
    send_signed(
        &mut relay,
        &room,
        &me,
        roster_hello::KIND,
        None,
        None,
        &hello.payload()?,
    )?;

    let deadline = Instant::now() + Duration::from_secs(timeout_secs.max(20));
    let mut hellos = BTreeMap::new();
    hellos.insert(participant, hello);
    let collected = collect_roster_hellos(
        &mut relay,
        &room,
        participant,
        roster_hello::PURPOSE_BOOTSTRAP,
        &ceremony_id,
        max_signers,
        // Everyone but us. Counting ourselves made the loop wait for a hello
        // that never comes, so every bootstrap ran to its full timeout.
        max_signers as usize - 1,
        None,
        deadline,
    )?;
    for (slot, hello) in collected {
        hellos.insert(slot, hello);
    }

    if hellos.len() != max_signers as usize {
        return Err(FfiError::Identity(format!(
            "roster bootstrap incomplete: {} of {max_signers} slots answered; \
             every participant must run the bootstrap at the same time",
            hellos.len()
        )));
    }

    let mut slots = Vec::with_capacity(max_signers as usize);
    for slot in 1..=max_signers {
        let hello = hellos.get(&slot).ok_or_else(|| {
            FfiError::Identity(format!(
                "roster bootstrap is missing a hello for slot {slot}"
            ))
        })?;
        let identity_pub = hex::encode(crate::identity::public_from_hex(&hello.identity_pub)?);
        slots.push(RosterSlot {
            slot,
            identity_pub,
            verifying_share: String::new(),
        });
    }
    roster::validate_roster_slots(&slots, max_signers)?;

    // Release our slot on the relay before the DKG joins with the same slot.
    drop(relay);

    // Self-signed invitation: every participant derived the same roster, so this
    // token only authorises *this* device in *this* slot for *this* ceremony. It
    // is never transmitted; `dkg_run_authenticated` re-validates it locally.
    let mut invite = roster::Invite {
        v: roster::INVITE_VERSION,
        vault_id: format!("bootstrap-{}", &room[..room.len().min(16)]),
        room_id: room,
        ceremony_id,
        slot: participant,
        identity_pub: me.public_hex(),
        inviter_slot: participant,
        inviter_identity_pub: String::new(),
        threshold,
        max_signers,
        expires_at_unix: unix_now() + 3600,
        roster: slots,
        sig: String::new(),
    };
    invite.seal(&me);
    let invite_json = invite.to_json()?;

    dkg_run_authenticated(
        participant,
        room_passphrase,
        relay_url,
        max_signers,
        threshold,
        identity_handle,
        invite_json,
        timeout_secs,
        state_dir,
    )
}

/// Adopt an existing vault into a roster — for vaults created before rosters
/// existed (the funded demo vault).
///
/// Devices exchange signed hellos that carry the vault group key and their FROST
/// verifying share. A hello is accepted only when:
///
/// * it reports the same group key as the local share;
/// * its verifying share is exactly the one this vault's public key package has
///   for that slot;
/// * slots and identities are distinct (no duplicate slot, no identity in two
///   slots);
/// * at least `threshold` devices took part (quorum);
/// * no slot is already bound to a different identity in the persisted roster.
///
/// Bindings are never changed: a later run may **add** slots that are still
/// missing, but changing an existing binding requires wiping the roster
/// explicitly. The returned JSON summary lists per-slot fingerprints so the UI
/// can ask users to compare them out of band.
#[uniffi::export]
pub fn roster_adopt(
    participant: u16,
    room_passphrase: String,
    relay_url: String,
    share: Arc<Share>,
    identity_handle: Arc<IdentityHandle>,
    state_dir: String,
    timeout_secs: u64,
) -> Result<String, FfiError> {
    let me = identity_handle.inner().clone();
    let (room_bytes, _key) = room_material(&room_passphrase)?;
    let room = hex::encode(room_bytes);

    let ak = share.ak_bytes()?;
    let ak_hex = hex::encode(ak);
    if share.slot()? != participant {
        return Err(FfiError::Identity(format!(
            "this share belongs to slot {}, not {participant}",
            share.slot()?
        )));
    }
    let our_share_hex = share.verifying_share_hex();

    let public = share.public_package();
    let max_signers = public.max_signers();
    if max_signers < 2 || max_signers > 8 {
        return Err(FfiError::Identity(
            "the share's public package has an implausible participant count".into(),
        ));
    }

    let mut verifying_shares: BTreeMap<u16, String> = BTreeMap::new();
    for (identifier, verifying_share) in public.verifying_shares() {
        let slot = identifier_u16(identifier)?;
        verifying_shares.insert(
            slot,
            hex::encode(
                verifying_share
                    .serialize()
                    .map_err(|e| FfiError::Frost(e.to_string()))?,
            ),
        );
    }
    if verifying_shares.get(&participant).map(|s| s.as_str()) != Some(our_share_hex.as_str()) {
        return Err(FfiError::Identity(format!(
            "this share does not match slot {participant} of its own public package"
        )));
    }

    // A persisted roster must load cleanly: a corrupt/foreign roster is never
    // silently ignored (that could rebind a slot or adopt the wrong vault).
    let existing = if roster::roster_path(&state_dir, &room).exists() {
        Some(Roster::load(&state_dir, &room)?)
    } else {
        None
    };
    if let Some(stored) = &existing {
        if stored.ak != ak_hex {
            return Err(FfiError::Identity(
                "this room already has a roster for a different vault".into(),
            ));
        }
        if stored.max_signers != max_signers {
            return Err(FfiError::Identity(
                "the persisted roster has a different participant count".into(),
            ));
        }
    }
    let threshold = public
        .min_signers()
        .or_else(|| existing.as_ref().map(|r| r.threshold))
        .ok_or_else(|| {
            FfiError::Identity(
                "cannot determine the vault threshold for adoption (share has no min_signers)"
                    .into(),
            )
        })?;
    if threshold < 2 || threshold > max_signers {
        return Err(FfiError::Identity(
            "the vault threshold is outside the participant set".into(),
        ));
    }
    if let Some(stored) = &existing {
        if stored.threshold != threshold {
            return Err(FfiError::Identity(
                "the persisted roster has a different threshold".into(),
            ));
        }
    }

    let ceremony_id = roster_hello::adopt_ceremony_id(&ak_hex);
    let mut relay = Relay::connect(&relay_url, &room, participant)?;
    let mut hello = RosterHello::new(
        roster_hello::PURPOSE_ADOPT,
        &ceremony_id,
        &room,
        participant,
        &me,
        Some(ak_hex.clone()),
        Some(our_share_hex.clone()),
    );
    hello.seal(&me);
    send_signed(
        &mut relay,
        &room,
        &me,
        roster_hello::KIND,
        None,
        None,
        &hello.payload()?,
    )?;

    let deadline = Instant::now() + Duration::from_secs(timeout_secs.max(10));
    let mut hellos = BTreeMap::new();
    hellos.insert(participant, hello);
    let collected = collect_roster_hellos(
        &mut relay,
        &room,
        participant,
        roster_hello::PURPOSE_ADOPT,
        &ceremony_id,
        max_signers,
        max_signers as usize - 1,
        // A quorum of `threshold` devices includes this one.
        Some(threshold - 1),
        deadline,
    )?;
    for (slot, hello) in collected {
        hellos.insert(slot, hello);
    }

    if hellos.len() < threshold as usize {
        return Err(FfiError::Identity(format!(
            "roster adoption needs a quorum of {threshold} devices, only {} answered",
            hellos.len()
        )));
    }

    // Per-hello vault checks: same group key, matching verifying share.
    let mut seen: BTreeMap<u16, String> = BTreeMap::new();
    for (slot, hello) in &hellos {
        roster_hello::check_adopt_hello(
            hello,
            &ak_hex,
            verifying_shares.get(slot).map(|s| s.as_str()),
        )?;
        let normalized = hex::encode(crate::identity::public_from_hex(&hello.identity_pub)?);
        seen.insert(*slot, normalized);
    }

    let existing_bindings: BTreeMap<u16, String> = existing
        .as_ref()
        .map(|r| {
            r.slots
                .iter()
                .map(|s| (s.slot, s.identity_pub.clone()))
                .collect()
        })
        .unwrap_or_default();
    let merged = roster_hello::merge_bindings(&existing_bindings, &seen)?;

    // Only slots present in this vault's public key package can be bound.
    let mut slots = Vec::new();
    for slot in 1..=max_signers {
        if let Some(identity_pub) = merged.get(&slot) {
            let verifying_share = verifying_shares.get(&slot).cloned().ok_or_else(|| {
                FfiError::Identity(format!("slot {slot} is not part of this vault"))
            })?;
            slots.push(RosterSlot {
                slot,
                identity_pub: identity_pub.clone(),
                verifying_share,
            });
        }
    }
    let adopted: Vec<u16> = slots
        .iter()
        .map(|s| s.slot)
        .filter(|slot| !existing_bindings.contains_key(slot))
        .collect();

    let orchard_address = match existing.as_ref().map(|r| r.orchard_address.clone()) {
        Some(address) if !address.is_empty() => address,
        _ => distributed_vault_view(share.clone(), room.clone())?.orchard_address_hex,
    };

    let new_roster = Roster {
        v: roster::ROSTER_VERSION,
        vault_id: existing
            .as_ref()
            .map(|r| r.vault_id.clone())
            .unwrap_or_else(|| format!("adopted-{}", &room[..room.len().min(16)])),
        room_id: room,
        ceremony_id,
        ak: ak_hex.clone(),
        orchard_address,
        threshold,
        max_signers,
        transcript_hash: hex::encode(roster::adoption_transcript_hash(&ak_hex, &slots)),
        slots,
    };
    new_roster.save(&state_dir)?;
    roster::summary_json(&new_roster, &adopted)
}

/// The persisted roster for this room, as the same JSON summary `rosterAdopt`
/// returns, or an empty string when no roster exists yet.
#[uniffi::export]
pub fn roster_state(state_dir: String, room_passphrase: String) -> Result<String, FfiError> {
    let (room_bytes, _key) = room_material(&room_passphrase)?;
    let room = hex::encode(room_bytes);
    if !roster::roster_path(&state_dir, &room).exists() {
        return Ok(String::new());
    }
    let loaded = Roster::load(&state_dir, &room)?;
    roster::summary_json(&loaded, &[])
}
