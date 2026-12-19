//! Vault roster, DKG invite and transcript digest.
//!
//! A vault is not just a group key: it is a *roster* binding each participant
//! slot to exactly one device identity. Both are needed to authorise anything:
//! the FROST share proves the right to spend, the roster proves which device may
//! act in which slot. A message signed by a valid key that is not in the roster
//! for the slot it claims is rejected, and an identity that appears in two slots
//! makes the roster invalid.
//!
//! The invite is what bootstraps a DKG: it is signed by the inviter's identity
//! and binds vault id, room id, ceremony id, slot, invitee identity, the full
//! roster and an expiry. A signer that receives an invite it cannot bind to its
//! own identity, its own slot, this room and a live expiry refuses to join.

use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use crate::identity::{
    self, verify_parts, Identity, INVITE_DOMAIN, ROSTER_DOMAIN, TRANSCRIPT_DOMAIN,
};
use crate::uniffi_api::FfiError;

pub const INVITE_VERSION: u32 = 1;
pub const ROSTER_VERSION: u32 = 1;

fn now_unix() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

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

/// A state-dir path component must be a short hex string, never a path.
fn safe_component(name: &str, what: &str) -> Result<(), FfiError> {
    if name.is_empty() || name.len() > 64 || !name.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err(FfiError::State(format!(
            "unsafe {what} (expected short hex)"
        )));
    }
    Ok(())
}

fn write_atomic(path: &Path, bytes: &[u8]) -> Result<(), FfiError> {
    let dir = path.parent().unwrap_or(Path::new("."));
    fs::create_dir_all(dir).map_err(|e| FfiError::State(format!("mkdir {dir:?}: {e}")))?;
    let tmp = path.with_extension("tmp");
    {
        use std::io::Write;
        let mut f =
            fs::File::create(&tmp).map_err(|e| FfiError::State(format!("create {tmp:?}: {e}")))?;
        f.write_all(bytes)
            .map_err(|e| FfiError::State(format!("write {tmp:?}: {e}")))?;
        f.sync_all()
            .map_err(|e| FfiError::State(format!("fsync {tmp:?}: {e}")))?;
    }
    fs::rename(&tmp, path).map_err(|e| FfiError::State(format!("rename {path:?}: {e}")))?;
    Ok(())
}

// ---------- slots ----------

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
pub struct RosterSlot {
    pub slot: u16,
    pub identity_pub: String,
    /// The FROST verifying share (hex), filled in once the DKG completes.
    #[serde(default)]
    pub verifying_share: String,
}

// ---------- invite ----------

/// A signed invitation to join one DKG ceremony.
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Invite {
    pub v: u32,
    /// Opaque vault identifier chosen by the inviter.
    pub vault_id: String,
    /// Public room id (hex) derived from the shared room passphrase.
    pub room_id: String,
    /// Random ceremony id: all DKG messages must carry it.
    pub ceremony_id: String,
    /// The slot this invite is for.
    pub slot: u16,
    /// The identity public key this invite is bound to (hex).
    pub identity_pub: String,
    pub inviter_slot: u16,
    pub inviter_identity_pub: String,
    pub threshold: u16,
    pub max_signers: u16,
    pub expires_at_unix: u64,
    pub roster: Vec<RosterSlot>,
    #[serde(default)]
    pub sig: String,
}

impl Invite {
    pub fn parse(json: &str) -> Result<Invite, FfiError> {
        serde_json::from_str(json).map_err(|e| FfiError::Identity(format!("invite JSON: {e}")))
    }

    pub fn to_json(&self) -> Result<String, FfiError> {
        serde_json::to_string(self).map_err(|e| FfiError::Identity(format!("invite JSON: {e}")))
    }

    /// Canonical field encoding (no domain prefix).
    pub fn canonical_bytes(&self) -> Vec<u8> {
        let mut b = Vec::new();
        push_u32(&mut b, self.v);
        push_bytes(&mut b, self.vault_id.as_bytes());
        push_bytes(&mut b, self.room_id.as_bytes());
        push_bytes(&mut b, self.ceremony_id.as_bytes());
        push_u16(&mut b, self.slot);
        push_bytes(&mut b, self.identity_pub.as_bytes());
        push_u16(&mut b, self.inviter_slot);
        push_bytes(&mut b, self.inviter_identity_pub.as_bytes());
        push_u16(&mut b, self.threshold);
        push_u16(&mut b, self.max_signers);
        b.extend_from_slice(&self.expires_at_unix.to_be_bytes());
        push_u32(&mut b, self.roster.len() as u32);
        for s in &self.roster {
            push_u16(&mut b, s.slot);
            push_bytes(&mut b, s.identity_pub.as_bytes());
        }
        b
    }

    /// Canonical bytes covered by the inviter's signature:
    /// `domain_bytes(INVITE_DOMAIN, [canonical_bytes])`.
    pub fn signing_bytes(&self) -> Vec<u8> {
        crate::identity::domain_bytes(INVITE_DOMAIN, &[&self.canonical_bytes()])
    }

    /// Sign as the inviter.
    pub fn seal(&mut self, inviter: &Identity) {
        self.inviter_identity_pub = inviter.public_hex();
        self.sig = hex::encode(inviter.sign(&self.signing_bytes()));
    }

    /// Verify the inviter's signature.
    pub fn verify_signature(&self) -> Result<(), FfiError> {
        let public = identity::public_from_hex(&self.inviter_identity_pub)?;
        let sig = hex::decode(&self.sig).map_err(|e| FfiError::Hex(e.to_string()))?;
        let sig: [u8; 64] = sig
            .try_into()
            .map_err(|_| FfiError::Hex("invite signature must be 64 bytes".into()))?;
        if !verify_parts(&public, INVITE_DOMAIN, &[&self.canonical_bytes()], &sig) {
            return Err(FfiError::Identity("invite signature is invalid".into()));
        }
        Ok(())
    }

    /// Validate everything a joining participant must check before it starts a
    /// ceremony: version, room, slot, identity, expiry, roster uniqueness.
    pub fn validate_for(
        &self,
        participant: u16,
        room_id: &str,
        identity_pub: &str,
    ) -> Result<(), FfiError> {
        if self.v != INVITE_VERSION {
            return Err(FfiError::Identity(format!(
                "unsupported invite version {}",
                self.v
            )));
        }
        if self.room_id != room_id {
            return Err(FfiError::Identity(
                "invite is for a different room/vault".into(),
            ));
        }
        if self.slot != participant {
            return Err(FfiError::Identity(format!(
                "invite is for slot {}, this device is slot {participant}",
                self.slot
            )));
        }
        if self.identity_pub != identity_pub {
            return Err(FfiError::Identity(
                "invite is bound to a different device identity".into(),
            ));
        }
        if self.expires_at_unix != 0 && now_unix() > self.expires_at_unix {
            return Err(FfiError::Identity("invite has expired".into()));
        }
        if self.threshold < 2 || self.threshold > self.max_signers || self.max_signers > 8 {
            return Err(FfiError::Identity(
                "invite has an invalid threshold / participant count".into(),
            ));
        }
        if self.ceremony_id.is_empty() || self.ceremony_id.len() > 64 {
            return Err(FfiError::Identity("invite has no ceremony id".into()));
        }
        validate_roster_slots(&self.roster, self.max_signers)?;
        match self
            .roster
            .iter()
            .find(|s| s.slot == self.slot)
            .map(|s| s.identity_pub.as_str())
        {
            Some(pubkey) if pubkey == identity_pub => {}
            _ => {
                return Err(FfiError::Identity(
                    "own slot is not bound to this identity in the invite roster".into(),
                ))
            }
        }
        if self.roster.len() != self.max_signers as usize {
            return Err(FfiError::Identity(
                "invite roster does not list every slot".into(),
            ));
        }
        // The inviter must itself be a member of the roster it is handing out.
        match self
            .roster
            .iter()
            .find(|s| s.slot == self.inviter_slot)
            .map(|s| s.identity_pub.as_str())
        {
            Some(pubkey) if pubkey == self.inviter_identity_pub => {}
            _ => {
                return Err(FfiError::Identity(
                    "invite signer is not bound to its slot in the roster".into(),
                ))
            }
        }
        self.verify_signature()
    }
}

/// Slots must be exactly `1..=max_signers`, and no identity may hold two slots.
pub fn validate_roster_slots(roster: &[RosterSlot], max_signers: u16) -> Result<(), FfiError> {
    if roster.len() != max_signers as usize {
        return Err(FfiError::Identity(format!(
            "roster lists {} slots, expected {max_signers}",
            roster.len()
        )));
    }
    let mut seen_slots = std::collections::BTreeSet::new();
    let mut seen_ids = std::collections::BTreeSet::new();
    for s in roster {
        if s.slot == 0 || s.slot > max_signers {
            return Err(FfiError::Identity(format!(
                "roster slot {} is outside 1..={max_signers}",
                s.slot
            )));
        }
        if !seen_slots.insert(s.slot) {
            return Err(FfiError::Identity(format!(
                "duplicate participant slot {} in roster",
                s.slot
            )));
        }
        // Normalise before comparing: hex is case-insensitive, and a malformed
        // key must fail here rather than later.
        let normalised = identity::public_from_hex(&s.identity_pub)
            .map(|p| hex::encode(p))
            .map_err(|_| {
                FfiError::Identity(format!("roster slot {} has a malformed identity", s.slot))
            })?;
        if !seen_ids.insert(normalised) {
            return Err(FfiError::Identity(format!(
                "one device identity appears in two roster slots (slot {})",
                s.slot
            )));
        }
    }
    Ok(())
}

// ---------- roster ----------

/// The completed, persisted description of a vault.
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Roster {
    pub v: u32,
    pub vault_id: String,
    pub room_id: String,
    pub ceremony_id: String,
    /// The FROST group key `ak` (hex).
    pub ak: String,
    /// The vault's raw Orchard address (43-byte hex), the change address.
    pub orchard_address: String,
    pub threshold: u16,
    pub max_signers: u16,
    /// Digest over the ceremony id, the roster and every round-1 package.
    pub transcript_hash: String,
    pub slots: Vec<RosterSlot>,
}

impl Roster {
    pub fn canonical_bytes(&self) -> Vec<u8> {
        let mut b = Vec::new();
        b.extend_from_slice(ROSTER_DOMAIN);
        b.push(0);
        b.extend_from_slice(&self.v.to_be_bytes());
        push_bytes(&mut b, self.vault_id.as_bytes());
        push_bytes(&mut b, self.room_id.as_bytes());
        push_bytes(&mut b, self.ceremony_id.as_bytes());
        push_bytes(&mut b, self.ak.as_bytes());
        push_bytes(&mut b, self.orchard_address.as_bytes());
        push_u16(&mut b, self.threshold);
        push_u16(&mut b, self.max_signers);
        push_bytes(&mut b, self.transcript_hash.as_bytes());
        let mut slots = self.slots.clone();
        slots.sort_by_key(|s| s.slot);
        b.extend_from_slice(&(slots.len() as u32).to_be_bytes());
        for s in &slots {
            push_u16(&mut b, s.slot);
            push_bytes(&mut b, s.identity_pub.as_bytes());
            push_bytes(&mut b, s.verifying_share.as_bytes());
        }
        b
    }

    /// `SHA-256(canonical roster)`. Sent in every signing request so a signer can
    /// detect a roster change between approval and signing.
    pub fn hash(&self) -> [u8; 32] {
        Sha256::digest(self.canonical_bytes()).into()
    }

    pub fn hash_hex(&self) -> String {
        hex::encode(self.hash())
    }

    pub fn identity_of(&self, slot: u16) -> Option<&str> {
        self.slots
            .iter()
            .find(|s| s.slot == slot)
            .map(|s| s.identity_pub.as_str())
    }

    pub fn slot_of_identity(&self, identity_pub: &str) -> Option<u16> {
        let want = identity::public_from_hex(identity_pub)
            .map(|p| hex::encode(p))
            .unwrap_or_default();
        self.slots
            .iter()
            .find(|s| {
                identity::public_from_hex(&s.identity_pub)
                    .map(|p| hex::encode(p) == want)
                    .unwrap_or(false)
            })
            .map(|s| s.slot)
    }

    pub fn ak_bytes(&self) -> Result<[u8; 32], FfiError> {
        let raw = hex::decode(&self.ak).map_err(|e| FfiError::Hex(e.to_string()))?;
        raw.try_into()
            .map_err(|_| FfiError::Identity("roster ak must be 32 bytes".into()))
    }

    pub fn vault_address_bytes(&self) -> Result<[u8; 43], FfiError> {
        let raw = hex::decode(&self.orchard_address).map_err(|e| FfiError::Hex(e.to_string()))?;
        raw.try_into()
            .map_err(|_| FfiError::Identity("vault address must be 43 bytes".into()))
    }

    /// The slot must exist and be bound to exactly this identity.
    pub fn verify_membership(&self, slot: u16, identity_pub: &str) -> Result<(), FfiError> {
        match self.identity_of(slot) {
            Some(expected) => {
                let a = identity::public_from_hex(expected)?;
                let b = identity::public_from_hex(identity_pub)?;
                if a != b {
                    return Err(FfiError::Identity(format!(
                        "slot {slot} is bound to a different device identity"
                    )));
                }
                Ok(())
            }
            None => Err(FfiError::Identity(format!(
                "slot {slot} is not part of this vault roster"
            ))),
        }
    }

    pub fn verify_verifying_share(
        &self,
        slot: u16,
        verifying_share_hex: &str,
    ) -> Result<(), FfiError> {
        let expected = self
            .slots
            .iter()
            .find(|s| s.slot == slot)
            .map(|s| s.verifying_share.as_str())
            .unwrap_or("");
        if expected.is_empty() || expected != verifying_share_hex {
            return Err(FfiError::Identity(format!(
                "slot {slot} verifying share does not match the roster"
            )));
        }
        Ok(())
    }

    pub fn save(&self, state_dir: impl AsRef<Path>) -> Result<(), FfiError> {
        safe_component(&self.room_id, "room id")?;
        let path = roster_path(state_dir.as_ref(), &self.room_id);
        let json = serde_json::to_vec_pretty(self)
            .map_err(|e| FfiError::State(format!("roster JSON: {e}")))?;
        write_atomic(&path, &json)
    }

    pub fn load(state_dir: impl AsRef<Path>, room_id: &str) -> Result<Roster, FfiError> {
        safe_component(room_id, "room id")?;
        let path = roster_path(state_dir.as_ref(), room_id);
        let raw = fs::read(&path).map_err(|e| {
            FfiError::State(format!(
                "no vault roster for room {room_id} at {path:?} ({e}); run dkgRunAuthenticated first"
            ))
        })?;
        let roster: Roster = serde_json::from_slice(&raw)
            .map_err(|e| FfiError::State(format!("roster parse: {e}")))?;
        if roster.room_id != room_id {
            return Err(FfiError::State("roster room id mismatch".into()));
        }
        Ok(roster)
    }
}

pub fn room_dir(state_dir: impl AsRef<Path>, room_id: &str) -> PathBuf {
    state_dir.as_ref().join("rooms").join(room_id)
}

pub fn roster_path(state_dir: impl AsRef<Path>, room_id: &str) -> PathBuf {
    room_dir(state_dir, room_id).join("roster.json")
}

/// Digest of the slot → identity bindings for one ceremony. Every DKG message
/// carries it, so a participant cannot be swapped mid-ceremony.
pub fn slot_roster_hash(ceremony_id: &str, slots: &[RosterSlot]) -> [u8; 32] {
    let mut b = Vec::new();
    b.extend_from_slice(ROSTER_DOMAIN);
    b.push(0);
    push_bytes(&mut b, ceremony_id.as_bytes());
    let mut sorted = slots.to_vec();
    sorted.sort_by_key(|s| s.slot);
    push_u32(&mut b, sorted.len() as u32);
    for s in &sorted {
        push_u16(&mut b, s.slot);
        push_bytes(&mut b, s.identity_pub.as_bytes());
    }
    Sha256::digest(&b).into()
}

/// Adoption transcript digest: the vault group key plus every bound slot with
/// its identity and verifying share. Adoption has no round-1 packages, so this
/// is the digest that stands in for the DKG transcript.
pub fn adoption_transcript_hash(ak_hex: &str, slots: &[RosterSlot]) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(TRANSCRIPT_DOMAIN);
    h.update((b"adopt-v1".len() as u32).to_be_bytes());
    h.update(b"adopt-v1");
    h.update((ak_hex.len() as u32).to_be_bytes());
    h.update(ak_hex.as_bytes());
    let mut sorted = slots.to_vec();
    sorted.sort_by_key(|s| s.slot);
    h.update((sorted.len() as u32).to_be_bytes());
    for s in &sorted {
        h.update(s.slot.to_be_bytes());
        h.update((s.identity_pub.len() as u32).to_be_bytes());
        h.update(s.identity_pub.as_bytes());
        h.update((s.verifying_share.len() as u32).to_be_bytes());
        h.update(s.verifying_share.as_bytes());
    }
    h.finalize().into()
}

/// UI-facing roster summary. `adopted` lists slots newly bound by the call that
/// produced this summary (empty when merely reading the state).
pub fn summary_json(roster: &Roster, adopted: &[u16]) -> Result<String, FfiError> {
    let mut sorted = roster.slots.clone();
    sorted.sort_by_key(|s| s.slot);

    let mut slots = Vec::with_capacity(sorted.len());
    let mut missing = Vec::new();
    for slot in 1..=roster.max_signers {
        match sorted.iter().find(|s| s.slot == slot) {
            Some(s) => {
                let public = identity::public_from_hex(&s.identity_pub)?;
                slots.push(serde_json::json!({
                    "slot": s.slot,
                    "fingerprint": identity::fingerprint_of(&public),
                    "identityPubHex": hex::encode(public),
                    "verifyingShareHex": s.verifying_share,
                }));
            }
            None => missing.push(slot),
        }
    }

    let value = serde_json::json!({
        "rosterHashHex": roster.hash_hex(),
        "threshold": roster.threshold,
        "maxSigners": roster.max_signers,
        "slots": slots,
        "adopted": adopted,
        "missing": missing,
    });
    serde_json::to_string(&value).map_err(|e| FfiError::State(format!("roster summary JSON: {e}")))
}

/// Deterministic digest of a DKG ceremony: ceremony id, roster hash and every
/// participant's round-1 package, sorted by slot. Every participant computes the
/// same value; a mismatch means the ceremonies diverged.
pub fn transcript_hash(
    ceremony_id: &str,
    roster_hash: &[u8; 32],
    commitments: &BTreeMap<u16, Vec<u8>>,
) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(TRANSCRIPT_DOMAIN);
    h.update((ceremony_id.len() as u32).to_be_bytes());
    h.update(ceremony_id.as_bytes());
    h.update(roster_hash);
    h.update((commitments.len() as u32).to_be_bytes());
    for (slot, pkg) in commitments {
        h.update(slot.to_be_bytes());
        h.update((pkg.len() as u32).to_be_bytes());
        h.update(pkg);
    }
    h.finalize().into()
}
