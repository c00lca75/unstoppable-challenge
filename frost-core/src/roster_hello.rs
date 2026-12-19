//! Signed "roster hellos": the bootstrap and adoption handshake.
//!
//! A hello is a small JSON message that claims one participant slot for one
//! device identity, signed by that identity and bound to the room, the purpose
//! (bootstrap vs adoption) and a ceremony/session id:
//!
//! ```json
//! { "v": 1, "purpose": "bootstrap", "ceremony_id": "…", "room_id": "…",
//!   "slot": 2, "identity_pub": "…", "group_key_hex": null,
//!   "verifying_share_hex": null, "sig": "…" }
//! ```
//!
//! The relay envelope around it (see [`crate::identity::Envelope`]) proves the
//! message came from the connection that claims slot `from`; the hello's own
//! signature proves the holder of `identity_pub` wrote exactly this slot,
//! room, purpose and ceremony. Both must agree.
//!
//! What this does **not** prove: that a slot belongs to the "right" person.
//! Slot allocation is a social decision; the cryptography only makes each slot
//! owned by one identity, visible as a fingerprint for out-of-band comparison.

use std::collections::BTreeMap;

use serde::{Deserialize, Serialize};

use crate::identity::{self, domain_bytes, Envelope, Identity};
use crate::uniffi_api::FfiError;

/// Relay message kind used for roster hellos.
pub const KIND: &str = "rhello";
/// Hello format version.
pub const VERSION: u32 = 1;
/// Purpose tag for `dkg_run_authenticated_bootstrap`.
pub const PURPOSE_BOOTSTRAP: &str = "bootstrap";
/// Purpose tag for `roster_adopt`.
pub const PURPOSE_ADOPT: &str = "adopt";
/// Domain separation for the hello signature.
pub const HELLO_DOMAIN: &[u8] = b"zkf-roster-hello-v1";
/// How long `roster_adopt` waits for additional devices after reaching quorum.
pub const ADOPT_SETTLE_MILLIS: u64 = 900;

fn push_u16(buf: &mut Vec<u8>, v: u16) {
    buf.extend_from_slice(&v.to_be_bytes());
}

fn push_u32(buf: &mut Vec<u8>, v: u32) {
    buf.extend_from_slice(&v.to_be_bytes());
}

fn push_bytes(buf: &mut Vec<u8>, bytes: &[u8]) {
    buf.extend_from_slice(&(bytes.len() as u32).to_be_bytes());
    buf.extend_from_slice(bytes);
}

fn push_opt(buf: &mut Vec<u8>, value: Option<&str>) {
    match value {
        Some(v) => {
            buf.push(1);
            push_bytes(buf, v.as_bytes());
        }
        None => buf.push(0),
    }
}

/// One signed claim: "slot N is this identity".
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
pub struct RosterHello {
    pub v: u32,
    /// `"bootstrap"` or `"adopt"`.
    pub purpose: String,
    /// Bootstrap ceremony id, or `adopt:<group key hex>`.
    pub ceremony_id: String,
    /// Public room id (hex) derived from the shared passphrase.
    pub room_id: String,
    pub slot: u16,
    /// The device identity public key (hex).
    pub identity_pub: String,
    /// Adoption only: the vault group key the device claims to hold a share of.
    #[serde(default)]
    pub group_key_hex: Option<String>,
    /// Adoption only: the device's FROST verifying share for its slot.
    #[serde(default)]
    pub verifying_share_hex: Option<String>,
    #[serde(default)]
    pub sig: String,
}

impl RosterHello {
    pub fn new(
        purpose: &str,
        ceremony_id: &str,
        room_id: &str,
        slot: u16,
        me: &Identity,
        group_key_hex: Option<String>,
        verifying_share_hex: Option<String>,
    ) -> Self {
        RosterHello {
            v: VERSION,
            purpose: purpose.to_string(),
            ceremony_id: ceremony_id.to_string(),
            room_id: room_id.to_string(),
            slot,
            identity_pub: me.public_hex(),
            group_key_hex,
            verifying_share_hex,
            sig: String::new(),
        }
    }

    /// Deterministic field encoding (no domain prefix).
    pub fn canonical_bytes(&self) -> Vec<u8> {
        let mut b = Vec::new();
        push_u32(&mut b, self.v);
        push_bytes(&mut b, self.purpose.as_bytes());
        push_bytes(&mut b, self.ceremony_id.as_bytes());
        push_bytes(&mut b, self.room_id.as_bytes());
        push_u16(&mut b, self.slot);
        push_bytes(&mut b, self.identity_pub.as_bytes());
        push_opt(&mut b, self.group_key_hex.as_deref());
        push_opt(&mut b, self.verifying_share_hex.as_deref());
        b
    }

    pub fn signing_bytes(&self) -> Vec<u8> {
        domain_bytes(HELLO_DOMAIN, &[&self.canonical_bytes()])
    }

    /// Sign with the device identity this hello claims.
    pub fn seal(&mut self, me: &Identity) {
        self.identity_pub = me.public_hex();
        self.sig = hex::encode(me.sign(&self.signing_bytes()));
    }

    pub fn verify_signature(&self) -> Result<(), FfiError> {
        let public = identity::public_from_hex(&self.identity_pub)?;
        let raw = hex::decode(&self.sig).map_err(|e| FfiError::Hex(e.to_string()))?;
        let sig: [u8; 64] = raw
            .try_into()
            .map_err(|_| FfiError::Hex("roster hello signature must be 64 bytes".into()))?;
        if !identity::verify_parts(&public, HELLO_DOMAIN, &[&self.canonical_bytes()], &sig) {
            return Err(FfiError::Identity(
                "roster hello signature is invalid".into(),
            ));
        }
        Ok(())
    }

    pub fn payload(&self) -> Result<String, FfiError> {
        serde_json::to_string(self)
            .map_err(|e| FfiError::Identity(format!("roster hello JSON: {e}")))
    }

    pub fn parse(payload: &str) -> Result<RosterHello, FfiError> {
        serde_json::from_str(payload)
            .map_err(|e| FfiError::Identity(format!("roster hello JSON: {e}")))
    }

    /// Validate one relay `msg` value for this room/purpose/ceremony.
    ///
    /// Returns `Ok(None)` for messages that are not roster hellos or that are
    /// our own echo; returns `Err` for a hello that is invalid in any way (we
    /// fail closed rather than silently ignoring a hostile claim).
    pub fn from_message(
        room: &str,
        m: &serde_json::Value,
        me: u16,
        purpose: &str,
        ceremony_id: &str,
        max_signers: u16,
    ) -> Result<Option<(u16, RosterHello)>, FfiError> {
        if m["op"].as_str() != Some("msg") || m["kind"].as_str() != Some(KIND) {
            return Ok(None);
        }
        let env = Envelope::from_value(room, m)?;
        let from = env.from;
        if from == 0 || from > max_signers {
            return Err(FfiError::Identity(format!(
                "roster hello came from slot {from}, outside 1..={max_signers}"
            )));
        }
        if from == me {
            return Ok(None);
        }
        // Envelope: proves the sender connection owns the claimed slot.
        let sender = env.verify()?;
        let hello = RosterHello::parse(&env.payload)?;
        if hello.v != VERSION {
            return Err(FfiError::Identity(format!(
                "roster hello has unsupported version {}",
                hello.v
            )));
        }
        if hello.purpose != purpose {
            return Err(FfiError::Identity(
                "roster hello belongs to a different roster operation".into(),
            ));
        }
        if hello.ceremony_id != ceremony_id {
            return Err(FfiError::Identity(
                "roster hello belongs to a different ceremony".into(),
            ));
        }
        if hello.room_id != room {
            return Err(FfiError::Identity(
                "roster hello belongs to a different room".into(),
            ));
        }
        if hello.slot != from {
            return Err(FfiError::Identity(format!(
                "roster hello claims slot {} but was sent from slot {from}",
                hello.slot
            )));
        }
        // Hello signature: proves the holder of `identity_pub` wrote this claim,
        // and that the identity is the one the envelope was signed with.
        let claimed = identity::public_from_hex(&hello.identity_pub)?;
        if claimed != sender {
            return Err(FfiError::Identity(
                "roster hello identity does not match the envelope signer".into(),
            ));
        }
        hello.verify_signature()?;
        Ok(Some((from, hello)))
    }
}

/// Reject a duplicate slot bound to another identity and one identity in two
/// slots. `identity_pub` is normalised before comparison.
pub fn check_binding(
    bindings: &BTreeMap<u16, String>,
    slot: u16,
    identity_pub: &str,
) -> Result<String, FfiError> {
    let normalised = hex::encode(identity::public_from_hex(identity_pub)?);
    if let Some(previous) = bindings.get(&slot) {
        if previous != &normalised {
            return Err(FfiError::Identity(format!(
                "slot {slot} is already bound to a different device identity"
            )));
        }
    }
    if let Some((other_slot, _)) = bindings
        .iter()
        .find(|(s, p)| **s != slot && p.as_str() == normalised.as_str())
    {
        return Err(FfiError::Identity(format!(
            "one device identity appears in two slots ({other_slot} and {slot})"
        )));
    }
    Ok(normalised)
}

/// Merge newly observed bindings into an existing roster. Existing bindings are
/// never changed: a slot already bound to a different identity is an error, and
/// the operator must wipe the roster explicitly.
pub fn merge_bindings(
    existing: &BTreeMap<u16, String>,
    seen: &BTreeMap<u16, String>,
) -> Result<BTreeMap<u16, String>, FfiError> {
    let mut merged = existing.clone();
    for (slot, identity_pub) in seen {
        if let Some(previous) = merged.get(slot) {
            if previous != identity_pub {
                return Err(FfiError::Identity(format!(
                    "refusing to rebind slot {slot} to a different identity (wipe the roster explicitly)"
                )));
            }
        }
        merged.insert(*slot, identity_pub.clone());
    }
    Ok(merged)
}

/// Adoption-only checks: the hello must report this vault's group key and the
/// verifying share that belongs to its slot.
pub fn check_adopt_hello(
    hello: &RosterHello,
    group_key_hex: &str,
    expected_verifying_share_hex: Option<&str>,
) -> Result<(), FfiError> {
    match hello.group_key_hex.as_deref() {
        Some(gk) if gk.eq_ignore_ascii_case(group_key_hex) => {}
        Some(_) => {
            return Err(FfiError::Identity(format!(
                "slot {} reported a different vault group key",
                hello.slot
            )))
        }
        None => {
            return Err(FfiError::Identity(format!(
                "slot {} did not report a vault group key",
                hello.slot
            )))
        }
    }
    let expected = expected_verifying_share_hex.ok_or_else(|| {
        FfiError::Identity(format!(
            "slot {} is not part of this vault's public key package",
            hello.slot
        ))
    })?;
    match hello.verifying_share_hex.as_deref() {
        Some(share) if share.eq_ignore_ascii_case(expected) => Ok(()),
        Some(_) => Err(FfiError::Identity(format!(
            "slot {} reported a verifying share that does not match the vault",
            hello.slot
        ))),
        None => Err(FfiError::Identity(format!(
            "slot {} did not report a verifying share",
            hello.slot
        ))),
    }
}

/// Ceremony id for a bootstrap roster handshake.
///
/// It must be identical on every device without a pre-shared invite, so it is
/// derived from the room id (which comes from the shared passphrase via Argon2)
/// and the ceremony parameters. It is unique per room/parameters and replay of a
/// different ceremony's hellos fails the binding check.
pub fn bootstrap_ceremony_id(room: &str, max_signers: u16, threshold: u16) -> String {
    use sha2::{Digest, Sha256};
    let mut h = Sha256::new();
    h.update(b"zkf-roster-bootstrap-ceremony-v1");
    h.update((room.len() as u32).to_be_bytes());
    h.update(room.as_bytes());
    h.update(max_signers.to_be_bytes());
    h.update(threshold.to_be_bytes());
    let digest: [u8; 32] = h.finalize().into();
    hex::encode(&digest[..16])
}

/// Ceremony/session id for a roster adoption of one vault in one room.
pub fn adopt_ceremony_id(group_key_hex: &str) -> String {
    format!("adopt:{group_key_hex}")
}
