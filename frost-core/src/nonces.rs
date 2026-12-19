//! One-shot, crash-safe nonce storage.
//!
//! A FROST Round-1 nonce pair must be used exactly once: reusing `(d, e)` leaks
//! a signer's long-term share. This store:
//!
//! - creates a nonce file per (session, signer-key) with `create_new` (no silent overwrite);
//! - marks it **used** atomically (write temp + fsync + rename) before handing the nonces out;
//! - refuses any `take` of a file already marked used, including after a restart.

use std::fs::{self, OpenOptions};
use std::io::Write;
use std::path::PathBuf;

use frost_core::round1::SigningNonces;
use serde::{Deserialize, Serialize};

use crate::error::{Error, P};

#[derive(Serialize, Deserialize)]
struct NonceRecord {
    session: String,
    key: String,
    #[serde(with = "hex")]
    nonces: Vec<u8>,
    used: bool,
}

/// A directory-backed nonce store.
pub struct NonceStore {
    dir: PathBuf,
}

impl NonceStore {
    pub fn new(dir: impl Into<PathBuf>) -> Result<Self, Error> {
        let dir = dir.into();
        fs::create_dir_all(&dir)?;
        Ok(NonceStore { dir })
    }

    fn path(&self, session: &[u8; 32], key: &str) -> PathBuf {
        self.dir
            .join(format!("{}-{}.json", hex::encode(session), key))
    }

    /// Persist fresh nonces for a (session, signer) keyed by `key`.
    /// Fails if a file already exists (no silent overwrite after a crash).
    pub fn persist(
        &self,
        session: &[u8; 32],
        key: &str,
        nonces: &SigningNonces<P>,
    ) -> Result<(), Error> {
        let path = self.path(session, key);
        let record = NonceRecord {
            session: hex::encode(session),
            key: key.to_string(),
            nonces: nonces
                .serialize()
                .map_err(|e| Error::Nonce(e.to_string()))?,
            used: false,
        };
        let json = serde_json::to_vec(&record)?;
        let mut f = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&path)
            .map_err(|e| Error::Nonce(format!("create {path:?}: {e}")))?;
        f.write_all(&json)?;
        Ok(())
    }

    /// Atomically mark the record used and return the nonces. Refuses reuse.
    pub fn take(&self, session: &[u8; 32], key: &str) -> Result<SigningNonces<P>, Error> {
        let path = self.path(session, key);
        let raw = fs::read(&path).map_err(|e| Error::Nonce(format!("read {path:?}: {e}")))?;
        let mut record: NonceRecord =
            serde_json::from_slice(&raw).map_err(|e| Error::Nonce(format!("parse: {e}")))?;
        if record.used {
            return Err(Error::Nonce(format!(
                "nonce for session {} key {} was already used",
                record.session, record.key
            )));
        }
        record.used = true;
        let json = serde_json::to_vec(&record)?;

        // Atomic replace: write temp, fsync, rename over the original.
        let tmp = path.with_extension("json.tmp");
        {
            let mut f = OpenOptions::new()
                .write(true)
                .create(true)
                .truncate(true)
                .open(&tmp)?;
            f.write_all(&json)?;
            f.sync_all()?;
        }
        fs::rename(&tmp, &path)?;

        let nonces =
            SigningNonces::deserialize(&record.nonces).map_err(|e| Error::Nonce(e.to_string()))?;
        Ok(nonces)
    }

    /// True if a record exists for (session, key) and is marked used.
    pub fn is_used(&self, session: &[u8; 32], key: &str) -> Result<bool, Error> {
        let path = self.path(session, key);
        if !path.exists() {
            return Ok(false);
        }
        let record: NonceRecord =
            serde_json::from_slice(&fs::read(&path)?).map_err(|e| Error::Nonce(e.to_string()))?;
        Ok(record.used)
    }
}

/// A stable key for a participant's identifier (hex of its scalar encoding).
pub fn signer_key(id: &frost_core::Identifier<P>) -> String {
    hex::encode(id.serialize())
}

/// Expose a stable key for a session id (used by tests).
pub fn session_key(id: &[u8; 32]) -> String {
    hex::encode(id)
}
