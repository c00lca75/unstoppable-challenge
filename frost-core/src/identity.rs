//! Per-device Ed25519 identity.
//!
//! **This key is not the FROST share.** The Ed25519 key proves *who sent a
//! message* (relay envelopes, DKG round messages, invites, roster binding); the
//! FROST share proves *who may spend*. They are generated, stored and used
//! separately, and losing the identity key cannot move funds.
//!
//! Design:
//! - every signed message is domain-separated and length-prefixed, so a
//!   signature made for one purpose (a relay envelope) can never be replayed as
//!   another (an invite, a DKG round-1 package);
//! - the relay envelope signature covers `room`, `kind`, `id`, `to`, `from` and
//!   `payload`, so an untrusted relay cannot re-target or re-attribute a message
//!   without breaking the signature. `seq` is excluded because the relay assigns
//!   it after the sender has signed; it is ordering metadata only and is never
//!   used for authorisation;
//! - the public key has a stable fingerprint (`SHA-256(FP_DOMAIN ‖ pub)`) that a
//!   user can compare out of band;
//! - the secret is stored in a `0600` file inside the caller-provided state
//!   directory (the app's private dir). It is never returned over FFI.

use std::fs::{self, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::Arc;

use ed25519_dalek::{Signature, Signer as _, SigningKey, VerifyingKey};
use rand::RngCore as _;
use serde::{Deserialize, Serialize};

use crate::uniffi_api::FfiError;

/// Domain for plain identity messages (`identitySign`/`identityVerify`).
pub const IDENTITY_DOMAIN: &[u8] = b"zkf-device-identity-msg-v1";
/// Domain for relay message envelopes.
pub const ENVELOPE_DOMAIN: &[u8] = b"zkf-relay-envelope-v1";
/// Domain for DKG invites.
pub const INVITE_DOMAIN: &[u8] = b"zkf-dkg-invite-v1";
/// Domain for the vault roster digest.
pub const ROSTER_DOMAIN: &[u8] = b"zkf-vault-roster-v1";
/// Domain for the DKG transcript digest.
pub const TRANSCRIPT_DOMAIN: &[u8] = b"zkf-dkg-transcript-v1";
/// Domain for the identity fingerprint.
pub const FINGERPRINT_DOMAIN: &[u8] = b"zkf-device-fingerprint-v1";

const IDENTITY_FILE: &str = "device_identity.json";

fn push_u16(buf: &mut Vec<u8>, v: u16) {
    buf.extend_from_slice(&v.to_be_bytes());
}

fn push_bytes(buf: &mut Vec<u8>, bytes: &[u8]) {
    buf.extend_from_slice(&(bytes.len() as u32).to_be_bytes());
    buf.extend_from_slice(bytes);
}

/// Length-prefixed, domain-separated canonical message.
pub fn domain_bytes(domain: &[u8], parts: &[&[u8]]) -> Vec<u8> {
    let mut b = Vec::with_capacity(64 + parts.iter().map(|p| p.len() + 4).sum::<usize>());
    b.extend_from_slice(domain);
    b.push(0);
    for p in parts {
        b.extend_from_slice(&(p.len() as u32).to_be_bytes());
        b.extend_from_slice(p);
    }
    b
}

// ---------- key handling ----------

/// A device identity key. Not the FROST share.
#[derive(Clone)]
pub struct Identity {
    key: SigningKey,
}

impl std::fmt::Debug for Identity {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Identity")
            .field("public", &hex::encode(self.public_bytes()))
            .finish()
    }
}

impl Identity {
    /// Fresh key from the OS RNG. Any 32 uniformly random bytes is a valid
    /// Ed25519 seed (RFC 8032 §5.1.5), so no extra RNG feature is needed.
    pub fn generate() -> Self {
        let mut seed = [0u8; 32];
        rand::rngs::OsRng.fill_bytes(&mut seed);
        Identity {
            key: SigningKey::from_bytes(&seed),
        }
    }

    pub fn from_seed(seed: &[u8; 32]) -> Self {
        Identity {
            key: SigningKey::from_bytes(seed),
        }
    }

    pub fn public_bytes(&self) -> [u8; 32] {
        self.key.verifying_key().to_bytes()
    }

    pub fn public_hex(&self) -> String {
        hex::encode(self.public_bytes())
    }

    /// `SHA-256(FINGERPRINT_DOMAIN ‖ public)`, hex. Stable, displayable.
    pub fn fingerprint(&self) -> String {
        fingerprint_of(&self.public_bytes())
    }

    pub fn sign(&self, message: &[u8]) -> [u8; 64] {
        self.key.sign(message).to_bytes()
    }

    /// Domain-separated signature over `parts`.
    pub fn sign_parts(&self, domain: &[u8], parts: &[&[u8]]) -> [u8; 64] {
        self.sign(&domain_bytes(domain, parts))
    }

    /// The 32-byte seed. Only used to persist the key into the state dir; never
    /// crosses the FFI boundary.
    pub(crate) fn secret_bytes(&self) -> [u8; 32] {
        self.key.to_bytes()
    }
}

/// `SHA-256(FINGERPRINT_DOMAIN ‖ public)`, hex. 16 bytes are enough to display;
/// the whole 32-byte digest is returned for exact comparison.
pub fn fingerprint_of(public: &[u8; 32]) -> String {
    use sha2::{Digest, Sha256};
    let mut h = Sha256::new();
    h.update(FINGERPRINT_DOMAIN);
    h.update(public);
    let digest: [u8; 32] = h.finalize().into();
    hex::encode(digest)
}

pub fn public_from_hex(s: &str) -> Result<[u8; 32], FfiError> {
    let bytes = hex::decode(s.trim()).map_err(|e| FfiError::Hex(e.to_string()))?;
    let arr: [u8; 32] = bytes
        .try_into()
        .map_err(|_| FfiError::Hex("identity public key must be 32 bytes".into()))?;
    // Reject non-canonical / small-order encodings at parse time.
    VerifyingKey::from_bytes(&arr)
        .map_err(|e| FfiError::Identity(format!("invalid Ed25519 public key: {e}")))?;
    Ok(arr)
}

fn sig_from_hex(s: &str) -> Result<[u8; 64], FfiError> {
    let bytes = hex::decode(s.trim()).map_err(|e| FfiError::Hex(e.to_string()))?;
    bytes
        .try_into()
        .map_err(|_| FfiError::Hex("signature must be 64 bytes".into()))
}

/// Verify a domain-separated signature.
pub fn verify_parts(public: &[u8; 32], domain: &[u8], parts: &[&[u8]], sig: &[u8; 64]) -> bool {
    let Ok(vk) = VerifyingKey::from_bytes(public) else {
        return false;
    };
    vk.verify_strict(&domain_bytes(domain, parts), &Signature::from_bytes(sig))
        .is_ok()
}

/// Verify a raw (already domain-separated by the caller) signature.
pub fn verify_raw(public: &[u8; 32], message: &[u8], sig: &[u8; 64]) -> bool {
    let Ok(vk) = VerifyingKey::from_bytes(public) else {
        return false;
    };
    vk.verify_strict(message, &Signature::from_bytes(sig))
        .is_ok()
}

// ---------- persistence ----------

#[derive(Serialize, Deserialize)]
struct IdentityRecord {
    v: u32,
    secret_hex: String,
    public_hex: String,
    created_at: u64,
}

pub fn identity_path(state_dir: impl AsRef<Path>) -> PathBuf {
    state_dir.as_ref().join(IDENTITY_FILE)
}

fn now_unix() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

fn restrict_permissions(path: &Path) -> Result<(), FfiError> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let mut perms = fs::metadata(path)
            .map_err(|e| FfiError::State(format!("stat {path:?}: {e}")))?
            .permissions();
        perms.set_mode(0o600);
        fs::set_permissions(path, perms)
            .map_err(|e| FfiError::State(format!("chmod {path:?}: {e}")))?;
    }
    #[cfg(not(unix))]
    {
        let _ = path;
    }
    Ok(())
}

/// Persist an identity into `state_dir/device_identity.json` (mode `0600`).
/// Overwrites atomically: temp file, fsync, rename.
pub fn save(identity: &Identity, state_dir: impl AsRef<Path>) -> Result<(), FfiError> {
    let dir = state_dir.as_ref();
    fs::create_dir_all(dir).map_err(|e| FfiError::State(format!("mkdir {dir:?}: {e}")))?;
    let path = identity_path(dir);
    let tmp = dir.join(format!("{IDENTITY_FILE}.tmp"));
    let record = IdentityRecord {
        v: 1,
        secret_hex: hex::encode(identity.secret_bytes()),
        public_hex: identity.public_hex(),
        created_at: now_unix(),
    };
    let json = serde_json::to_vec(&record).map_err(|e| FfiError::State(e.to_string()))?;

    let mut opts = OpenOptions::new();
    opts.write(true).create(true).truncate(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.mode(0o600);
    }
    let mut f = opts
        .open(&tmp)
        .map_err(|e| FfiError::State(format!("create {tmp:?}: {e}")))?;
    f.write_all(&json)
        .map_err(|e| FfiError::State(format!("write {tmp:?}: {e}")))?;
    f.sync_all()
        .map_err(|e| FfiError::State(format!("fsync {tmp:?}: {e}")))?;
    drop(f);
    fs::rename(&tmp, &path).map_err(|e| FfiError::State(format!("rename: {e}")))?;
    restrict_permissions(&path)?;
    Ok(())
}

/// Load the identity from `state_dir`. Fails when the file is absent: it is
/// never silently generated, because a replaced identity must be noticed.
pub fn load(state_dir: impl AsRef<Path>) -> Result<Identity, FfiError> {
    let path = identity_path(state_dir.as_ref());
    let raw = fs::read(&path)
        .map_err(|e| FfiError::State(format!("no device identity at {path:?}: {e}")))?;
    let record: IdentityRecord =
        serde_json::from_slice(&raw).map_err(|e| FfiError::State(format!("parse: {e}")))?;
    let seed_bytes =
        hex::decode(&record.secret_hex).map_err(|e| FfiError::State(format!("secret hex: {e}")))?;
    let seed: [u8; 32] = seed_bytes
        .try_into()
        .map_err(|_| FfiError::State("identity secret must be 32 bytes".into()))?;
    let identity = Identity::from_seed(&seed);
    if identity.public_hex() != record.public_hex {
        return Err(FfiError::State(
            "device identity file is inconsistent (public key mismatch)".into(),
        ));
    }
    Ok(identity)
}

/// True when a device identity file exists in `state_dir`.
pub fn is_present(state_dir: impl AsRef<Path>) -> bool {
    identity_path(state_dir.as_ref()).exists()
}

// ---------- relay envelopes ----------

/// A signed relay message envelope. The relay only forwards it; every client
/// must verify it before acting on the payload.
#[derive(Clone, Debug)]
pub struct Envelope {
    pub room: String,
    pub kind: String,
    pub id: Option<String>,
    pub to: Option<u16>,
    pub from: u16,
    pub payload: String,
    pub identity: Option<String>,
    pub sig: Option<String>,
}

impl Envelope {
    pub fn new(
        room: impl Into<String>,
        kind: impl Into<String>,
        id: Option<String>,
        to: Option<u16>,
        from: u16,
        payload: impl Into<String>,
    ) -> Self {
        Envelope {
            room: room.into(),
            kind: kind.into(),
            id,
            to,
            from,
            payload: payload.into(),
            identity: None,
            sig: None,
        }
    }

    /// Canonical bytes covered by the signature.
    ///
    /// `seq` is deliberately absent: the relay numbers messages after the sender
    /// has signed. It is ordering metadata, never authorisation.
    pub fn signing_bytes(&self) -> Vec<u8> {
        let mut b = Vec::with_capacity(64 + self.payload.len());
        b.extend_from_slice(ENVELOPE_DOMAIN);
        b.push(0);
        push_bytes(&mut b, self.room.as_bytes());
        push_bytes(&mut b, self.kind.as_bytes());
        match &self.id {
            Some(id) => {
                b.push(1);
                push_bytes(&mut b, id.as_bytes());
            }
            None => b.push(0),
        }
        match self.to {
            Some(to) => {
                b.push(1);
                push_u16(&mut b, to);
            }
            None => b.push(0),
        }
        push_u16(&mut b, self.from);
        push_bytes(&mut b, self.payload.as_bytes());
        b
    }

    /// Attach the sender identity and signature.
    pub fn sign(mut self, identity: &Identity) -> Self {
        self.identity = Some(identity.public_hex());
        self.sig = Some(hex::encode(identity.sign(&self.signing_bytes())));
        self
    }

    /// Verify the envelope. The `from` slot must match the signer's identity
    /// binding, which the caller checks against the roster; here we only prove
    /// that the holder of `identity` produced exactly this room/kind/to/payload.
    pub fn verify(&self) -> Result<[u8; 32], FfiError> {
        let identity_hex = self
            .identity
            .as_deref()
            .ok_or_else(|| FfiError::Identity("unsigned relay envelope".into()))?;
        let sig_hex = self
            .sig
            .as_deref()
            .ok_or_else(|| FfiError::Identity("relay envelope without signature".into()))?;
        let public = public_from_hex(identity_hex)?;
        let sig = sig_from_hex(sig_hex)?;
        if !verify_raw(&public, &self.signing_bytes(), &sig) {
            return Err(FfiError::Identity(format!(
                "bad envelope signature from slot {}",
                self.from
            )));
        }
        Ok(public)
    }

    /// Parse an envelope out of a relay `msg` JSON value.
    pub fn from_value(room: &str, m: &serde_json::Value) -> Result<Self, FfiError> {
        let op = m["op"].as_str().unwrap_or("");
        if op != "msg" {
            return Err(FfiError::Network(format!("not a relay message: {op}")));
        }
        Ok(Envelope {
            room: room.to_string(),
            kind: m["kind"].as_str().unwrap_or("").to_string(),
            id: m["id"].as_str().map(|s| s.to_string()),
            to: m["to"].as_u64().map(|v| v as u16),
            from: m["from"].as_u64().unwrap_or(0) as u16,
            payload: m["payload"].as_str().unwrap_or("").to_string(),
            identity: m["identity"].as_str().map(|s| s.to_string()),
            sig: m["sig"].as_str().map(|s| s.to_string()),
        })
    }
}

// ---------- UniFFI surface ----------

/// Opaque handle to a device identity. The secret is never exported.
#[derive(uniffi::Object)]
pub struct IdentityHandle {
    identity: Identity,
}

impl IdentityHandle {
    pub fn inner(&self) -> &Identity {
        &self.identity
    }
}

fn handle_of(identity: Identity) -> Arc<IdentityHandle> {
    Arc::new(IdentityHandle { identity })
}

/// Generate an in-memory device identity (not persisted). Call
/// `identitySave`/`identityGenerateIn` to persist it.
#[uniffi::export]
pub fn identity_generate() -> Arc<IdentityHandle> {
    handle_of(Identity::generate())
}

/// Generate a device identity and persist it into `state_dir`
/// (`device_identity.json`, mode `0600`). Refuses to overwrite an existing one.
#[uniffi::export]
pub fn identity_generate_in(state_dir: String) -> Result<Arc<IdentityHandle>, FfiError> {
    if is_present(&state_dir) {
        return Err(FfiError::State(
            "a device identity already exists in this state dir; refusing to replace it".into(),
        ));
    }
    let identity = Identity::generate();
    save(&identity, &state_dir)?;
    Ok(handle_of(identity))
}

/// Load the persisted device identity.
#[uniffi::export]
pub fn identity_load(state_dir: String) -> Result<Arc<IdentityHandle>, FfiError> {
    Ok(handle_of(load(&state_dir)?))
}

/// Persist an identity handle into `state_dir`.
#[uniffi::export]
pub fn identity_save(handle: Arc<IdentityHandle>, state_dir: String) -> Result<(), FfiError> {
    save(handle.inner(), &state_dir)
}

/// Ed25519 public key, 32-byte hex.
#[uniffi::export]
pub fn identity_public_hex(handle: Arc<IdentityHandle>) -> String {
    handle.inner().public_hex()
}

/// Stable fingerprint of the identity public key, hex.
#[uniffi::export]
pub fn identity_fingerprint(handle: Arc<IdentityHandle>) -> String {
    handle.inner().fingerprint()
}

/// Fingerprint of any identity public key (for out-of-band comparison).
#[uniffi::export]
pub fn identity_fingerprint_of(public_hex: String) -> Result<String, FfiError> {
    Ok(fingerprint_of(&public_from_hex(&public_hex)?))
}

/// Sign a domain-separated message with the device identity.
#[uniffi::export]
pub fn identity_sign(handle: Arc<IdentityHandle>, message_hex: String) -> Result<String, FfiError> {
    let message = hex::decode(message_hex.trim()).map_err(|e| FfiError::Hex(e.to_string()))?;
    Ok(hex::encode(
        handle.inner().sign_parts(IDENTITY_DOMAIN, &[&message]),
    ))
}

/// Verify a signature produced by `identitySign`.
#[uniffi::export]
pub fn identity_verify(
    public_hex: String,
    message_hex: String,
    sig_hex: String,
) -> Result<bool, FfiError> {
    let public = public_from_hex(&public_hex)?;
    let message = hex::decode(message_hex.trim()).map_err(|e| FfiError::Hex(e.to_string()))?;
    let sig = sig_from_hex(&sig_hex)?;
    Ok(verify_parts(&public, IDENTITY_DOMAIN, &[&message], &sig))
}

/// Sign a caller-chosen domain with the device identity (advanced; the domain
/// must be a fixed protocol label, never attacker-controlled text).
#[uniffi::export]
pub fn identity_sign_domain(
    handle: Arc<IdentityHandle>,
    domain: String,
    message_hex: String,
) -> Result<String, FfiError> {
    let message = hex::decode(message_hex.trim()).map_err(|e| FfiError::Hex(e.to_string()))?;
    Ok(hex::encode(
        handle.inner().sign_parts(domain.as_bytes(), &[&message]),
    ))
}

/// Verify a signature produced by `identitySignDomain`.
#[uniffi::export]
pub fn identity_verify_domain(
    public_hex: String,
    domain: String,
    message_hex: String,
    sig_hex: String,
) -> Result<bool, FfiError> {
    let public = public_from_hex(&public_hex)?;
    let message = hex::decode(message_hex.trim()).map_err(|e| FfiError::Hex(e.to_string()))?;
    let sig = sig_from_hex(&sig_hex)?;
    Ok(verify_parts(&public, domain.as_bytes(), &[&message], &sig))
}
