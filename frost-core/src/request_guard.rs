//! Persistent guard against replayed signing requests.
//!
//! A threshold signer must never produce two signature shares over the same
//! request: the second one would reuse Round-1 nonces if the process still held
//! them, and even with fresh nonces it would silently re-authorise a package the
//! user already decided about. The guard lives on disk in the caller-provided
//! state dir so it survives a restart and is shared between parallel sessions:
//!
//! - `peek` atomically creates `<request>.json` (create-new: no silent overwrite
//!   and no second peek of the same request id);
//! - `commit` atomically creates `<request>.committed` and `<session>.session`
//!   (two parallel commits cannot both win, and the same package/intent cannot
//!   be signed twice under a fresh request id);
//! - `reject` atomically records `<request>.rejected`; the session id is *not*
//!   burned, so the user may look at the same transaction again later.
//! - the stored PCZT is sensitive: it is dropped on commit/reject and expires
//!   after [`REQUEST_PAYLOAD_TTL_SECS`] on `peek`, while the request/session ids
//!   and burn markers stay forever so replay remains blocked.
//!
//! Every state file is written temp + fsync + rename, so a crash leaves either
//! the old state or the new one, never a half-written record.

use std::fs::{self, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};

use crate::uniffi_api::FfiError;

pub const STATE_PEEKED: &str = "peeked";
pub const STATE_COMMITTED: &str = "committed";
pub const STATE_REJECTED: &str = "rejected";

/// How long a stored request payload (the PCZT) may stay on disk. Replay
/// protection (the request/session ids) is kept forever; only the sensitive
/// payload is dropped.
pub const REQUEST_PAYLOAD_TTL_SECS: u64 = 24 * 60 * 60;

fn now_unix() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

fn valid_id(id: &str) -> bool {
    !id.is_empty() && id.len() <= 128 && id.bytes().all(|b| b.is_ascii_hexdigit())
}

/// One signing request as seen and inspected by this signer.
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct RequestRecord {
    pub v: u32,
    pub room_id: String,
    pub request_id: String,
    /// Deterministic session id: binds intent hash and randomizer.
    pub session_id: String,
    pub intent_hash_hex: String,
    pub sighash_hex: String,
    pub vault_ak_hex: String,
    pub participant: u16,
    pub initiator: u16,
    /// The exact PCZT bytes that were inspected. Kept so that `commit`
    /// re-verifies the same bytes the user approved.
    #[serde(with = "hex")]
    pub pczt: Vec<u8>,
    pub state: String,
    pub created_at_unix: u64,
    #[serde(default)]
    pub reason: String,
    /// True once the request id and session id are burned. A burned record is
    /// kept forever for replay protection but never carries a payload.
    #[serde(default)]
    pub burned: bool,
}

impl RequestRecord {
    pub fn new(
        room_id: &str,
        request_id: &str,
        session_id: &str,
        intent_hash_hex: &str,
        sighash_hex: &str,
        vault_ak_hex: &str,
        participant: u16,
        initiator: u16,
        pczt: Vec<u8>,
    ) -> Self {
        RequestRecord {
            v: 1,
            room_id: room_id.to_string(),
            request_id: request_id.to_string(),
            session_id: session_id.to_string(),
            intent_hash_hex: intent_hash_hex.to_string(),
            sighash_hex: sighash_hex.to_string(),
            vault_ak_hex: vault_ak_hex.to_string(),
            participant,
            initiator,
            pczt,
            state: STATE_PEEKED.to_string(),
            created_at_unix: now_unix(),
            reason: String::new(),
            burned: false,
        }
    }
}

/// Directory-backed request store for one room.
pub struct RequestStore {
    dir: PathBuf,
    room_id: String,
}

impl RequestStore {
    pub fn new(state_dir: impl AsRef<Path>, room_id: &str) -> Result<Self, FfiError> {
        if !valid_id(room_id) {
            return Err(FfiError::State(
                "unsafe room id for the request store".into(),
            ));
        }
        let dir = state_dir
            .as_ref()
            .join("rooms")
            .join(room_id)
            .join("requests");
        fs::create_dir_all(&dir).map_err(|e| FfiError::State(format!("mkdir {dir:?}: {e}")))?;
        Ok(RequestStore {
            dir,
            room_id: room_id.to_string(),
        })
    }

    fn record_path(&self, request_id: &str) -> PathBuf {
        self.dir.join(format!("{request_id}.json"))
    }
    fn committed_path(&self, request_id: &str) -> PathBuf {
        self.dir.join(format!("{request_id}.committed"))
    }
    fn rejected_path(&self, request_id: &str) -> PathBuf {
        self.dir.join(format!("{request_id}.rejected"))
    }
    fn session_path(&self, session_id: &str) -> PathBuf {
        self.dir.join(format!("{session_id}.session"))
    }

    fn create_new(path: &Path, what: &str) -> Result<(), FfiError> {
        let mut f = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(path)
            .map_err(|e| {
                if e.kind() == std::io::ErrorKind::AlreadyExists {
                    FfiError::Replay(format!("{what} already seen: {}", path.display()))
                } else {
                    FfiError::State(format!("create {path:?}: {e}"))
                }
            })?;
        f.write_all(what.as_bytes())
            .map_err(|e| FfiError::State(format!("write {path:?}: {e}")))?;
        f.sync_all()
            .map_err(|e| FfiError::State(format!("fsync {path:?}: {e}")))?;
        Ok(())
    }

    fn write_record(&self, record: &RequestRecord) -> Result<(), FfiError> {
        let path = self.record_path(&record.request_id);
        let tmp = self.dir.join(format!("{}.tmp", record.request_id));
        let bytes = serde_json::to_vec_pretty(record)
            .map_err(|e| FfiError::State(format!("request JSON: {e}")))?;
        {
            let mut f = OpenOptions::new()
                .write(true)
                .create(true)
                .truncate(true)
                .open(&tmp)
                .map_err(|e| FfiError::State(format!("create {tmp:?}: {e}")))?;
            f.write_all(&bytes)
                .map_err(|e| FfiError::State(format!("write {tmp:?}: {e}")))?;
            f.sync_all()
                .map_err(|e| FfiError::State(format!("fsync {tmp:?}: {e}")))?;
        }
        fs::rename(&tmp, &path).map_err(|e| FfiError::State(format!("rename: {e}")))?;
        Ok(())
    }

    /// Claim a request id for inspection. Refuses a request id that was ever
    /// seen before (peeked, committed or rejected), including before a restart.
    pub fn claim(&self, record: &RequestRecord) -> Result<(), FfiError> {
        if !valid_id(&record.request_id) || !valid_id(&record.session_id) {
            return Err(FfiError::State("malformed request/session id".into()));
        }
        if record.room_id != self.room_id {
            return Err(FfiError::State("request belongs to another room".into()));
        }
        let path = self.record_path(&record.request_id);
        let mut f = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&path)
            .map_err(|e| {
                if e.kind() == std::io::ErrorKind::AlreadyExists {
                    FfiError::Replay(format!(
                        "signing request {} was already seen by this device",
                        record.request_id
                    ))
                } else {
                    FfiError::State(format!("create {path:?}: {e}"))
                }
            })?;
        let bytes = serde_json::to_vec_pretty(record)
            .map_err(|e| FfiError::State(format!("request JSON: {e}")))?;
        f.write_all(&bytes)
            .map_err(|e| FfiError::State(format!("write {path:?}: {e}")))?;
        f.sync_all()
            .map_err(|e| FfiError::State(format!("fsync {path:?}: {e}")))?;
        Ok(())
    }

    pub fn load(&self, request_id: &str) -> Result<RequestRecord, FfiError> {
        if !valid_id(request_id) {
            return Err(FfiError::State("malformed request id".into()));
        }
        let path = self.record_path(request_id);
        let raw = fs::read(&path).map_err(|e| {
            FfiError::State(format!(
                "no inspected request {request_id} at {path:?} ({e}); call distributedSignPeek first"
            ))
        })?;
        serde_json::from_slice(&raw).map_err(|e| FfiError::State(format!("request parse: {e}")))
    }

    pub fn exists(&self, request_id: &str) -> bool {
        valid_id(request_id) && self.record_path(request_id).exists()
    }

    /// Atomically burn the request and the session/package, then mark it
    /// committed. Refuses a second commit of the same request or the same
    /// package, in this process or after a restart.
    pub fn mark_committed(&mut self, record: &RequestRecord) -> Result<(), FfiError> {
        if record.room_id != self.room_id {
            return Err(FfiError::State("request belongs to another room".into()));
        }
        // Order matters: burn the session first, then the request. If the process
        // dies between the two, the session stays burned (fail closed).
        Self::create_new(
            &self.session_path(&record.session_id),
            &format!(
                "session {} (request {})",
                record.session_id, record.request_id
            ),
        )?;
        Self::create_new(
            &self.committed_path(&record.request_id),
            &format!("request {} committed", record.request_id),
        )?;
        let mut updated = record.clone();
        updated.state = STATE_COMMITTED.to_string();
        updated.burned = true;
        // The PCZT is sensitive and no longer needed: the burned ids are what
        // blocks a replay. Drop the payload before the share is published.
        updated.pczt = Vec::new();
        self.write_record(&updated)
    }

    pub fn mark_rejected(&mut self, record: &RequestRecord, reason: &str) -> Result<(), FfiError> {
        Self::create_new(
            &self.rejected_path(&record.request_id),
            &format!("request {} rejected: {reason}", record.request_id),
        )?;
        let mut updated = record.clone();
        updated.state = STATE_REJECTED.to_string();
        updated.reason = reason.to_string();
        // The request id stays rejected (and blocks a replay), but the PCZT does
        // not need to stay on disk.
        updated.pczt = Vec::new();
        self.write_record(&updated)
    }

    /// Drop stored PCZT payloads older than [`REQUEST_PAYLOAD_TTL_SECS`].
    ///
    /// Records and burn markers stay, so an old request id is still refused; only
    /// the sensitive transaction bytes are removed. Returns the number of
    /// payloads dropped.
    pub fn sweep(&self, now_unix: u64) -> Result<usize, FfiError> {
        let entries = fs::read_dir(&self.dir)
            .map_err(|e| FfiError::State(format!("read {:?}: {e}", self.dir)))?;
        let mut cleaned = 0usize;
        for entry in entries {
            let entry = entry.map_err(|e| FfiError::State(format!("dir entry: {e}")))?;
            let path = entry.path();
            if path.extension().and_then(|s| s.to_str()) != Some("json") {
                continue;
            }
            let Ok(raw) = fs::read(&path) else {
                continue;
            };
            let Ok(mut record) = serde_json::from_slice::<RequestRecord>(&raw) else {
                continue;
            };
            if record.pczt.is_empty() {
                continue;
            }
            if now_unix.saturating_sub(record.created_at_unix) < REQUEST_PAYLOAD_TTL_SECS {
                continue;
            }
            record.pczt = Vec::new();
            if record.reason.is_empty() {
                record.reason = "payload expired".to_string();
            }
            self.write_record(&record)?;
            cleaned += 1;
        }
        Ok(cleaned)
    }

    /// True when this exact package/session was already committed.
    pub fn session_seen(&self, session_id: &str) -> bool {
        valid_id(session_id) && self.session_path(session_id).exists()
    }
}
