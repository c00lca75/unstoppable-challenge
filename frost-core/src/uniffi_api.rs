//! UniFFI surface for the FROST core.
//!
//! Safety rules enforced here:
//! - the participant's secret share lives only inside the opaque [`Share`] object
//!   (never a `String`/record; no getter returns it);
//! - FROST Round-1 nonces live only inside the opaque [`Signer`] object and are
//!   consumed exactly once by [`Signer::sign`]; they are never exported;
//! - a [`Signer`] refuses a second `sign` (replay / nonce reuse);
//! - `alpha` is imported from the PCZT (PCZT-bound), never generated here.

use std::sync::{Arc, Mutex};

use frost_core::keys::{KeyPackage, PublicKeyPackage, VerifyingShare};
use frost_core::{round1, round2, Identifier, Signature, SigningPackage, VerifyingKey};

use crate::curve;
use crate::error::{Error, P};
use crate::vault::{build_vault, default_viewing_material};
use crate::Scalar;

// ---------- errors ----------

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum FfiError {
    #[error("invalid hex: {0}")]
    Hex(String),
    #[error("invalid scalar/point: {0}")]
    Curve(String),
    #[error("frost: {0}")]
    Frost(String),
    #[error("wrong state: {0}")]
    State(String),
    #[error("pczt: {0}")]
    Pczt(String),
    #[error("setup: {0}")]
    Setup(String),
    #[error("wallet: {0}")]
    Wallet(String),
    #[error("network: {0}")]
    Network(String),
    #[error("identity: {0}")]
    Identity(String),
    #[error("replay: {0}")]
    Replay(String),
    #[error("approval: {0}")]
    Approval(String),
}

impl From<Error> for FfiError {
    fn from(e: Error) -> Self {
        match e {
            Error::Frost(x) => FfiError::Frost(x.to_string()),
            Error::InvalidRandomizer(s) => FfiError::Curve(s),
            Error::Point(s) => FfiError::Curve(s),
            Error::PcztParse(s) | Error::PcztVerify(s) | Error::PcztSigner(s) => FfiError::Pczt(s),
            Error::ShareFile(s) => FfiError::Setup(s),
            Error::Nonce(s) => FfiError::State(s),
            other => FfiError::Setup(other.to_string()),
        }
    }
}

fn hexb(s: &str) -> Result<Vec<u8>, FfiError> {
    hex::decode(s).map_err(|e| FfiError::Hex(e.to_string()))
}
fn arr32(v: &[u8]) -> Result<[u8; 32], FfiError> {
    v.try_into()
        .map_err(|_| FfiError::Hex("expected 32 bytes".into()))
}

// ---------- vault view ----------

#[derive(uniffi::Record, Clone)]
pub struct VaultView {
    pub fvk_hex: String,
    pub orchard_address_hex: String,
}

// ---------- Share (opaque) ----------

/// A participant's threshold share. The secret signing share lives inside; no
/// method returns it.
#[derive(uniffi::Object)]
pub struct Share {
    key_package: KeyPackage<P>,
    public: PublicKeyPackage<P>,
    group_key: VerifyingKey<P>,
}

impl Share {
    /// Internal constructor for the wallet layer (share-backup import).
    pub(crate) fn from_parts(
        key_package: KeyPackage<P>,
        public: PublicKeyPackage<P>,
        group_key: VerifyingKey<P>,
    ) -> Self {
        Share {
            key_package,
            public,
            group_key,
        }
    }

    /// The vault group key `ak` as 32 bytes.
    pub(crate) fn ak_bytes(&self) -> Result<[u8; 32], FfiError> {
        self.group_key
            .serialize()
            .map_err(|e| FfiError::Frost(e.to_string()))?
            .try_into()
            .map_err(|_| FfiError::Setup("bad ak length".into()))
    }

    /// This participant's slot (identifier as `u16`, the DKG's numbering).
    pub(crate) fn slot(&self) -> Result<u16, FfiError> {
        let bytes = self.key_package.identifier().serialize();
        if bytes.len() < 2 {
            return Err(FfiError::Setup("bad identifier".into()));
        }
        Ok(u16::from_le_bytes([bytes[0], bytes[1]]))
    }

    pub(crate) fn key_package(&self) -> &KeyPackage<P> {
        &self.key_package
    }

    pub(crate) fn public_package(&self) -> &PublicKeyPackage<P> {
        &self.public
    }

    /// Serialize the secret key package and the public package for an encrypted
    /// backup. Never exposed as plain FFI data.
    pub(crate) fn export_parts(&self) -> Result<(Vec<u8>, Vec<u8>), FfiError> {
        let kp = self
            .key_package
            .serialize()
            .map_err(|e| FfiError::Frost(e.to_string()))?;
        let public = self
            .public
            .serialize()
            .map_err(|e| FfiError::Frost(e.to_string()))?;
        Ok((kp, public))
    }

    /// Rebuild a share from decrypted backup bytes.
    pub(crate) fn import_parts(kp: &[u8], public: &[u8]) -> Result<Arc<Share>, FfiError> {
        let key_package = KeyPackage::<P>::deserialize(kp)
            .map_err(|e| FfiError::Frost(format!("key package: {e}")))?;
        let public = PublicKeyPackage::<P>::deserialize(public)
            .map_err(|e| FfiError::Frost(format!("public package: {e}")))?;
        let group_key = *public.verifying_key();
        Ok(Arc::new(Share {
            key_package,
            public,
            group_key,
        }))
    }
}

#[uniffi::export]
impl Share {
    /// The participant identifier (public), as a decimal string.
    pub fn identifier(&self) -> String {
        format!("{:?}", self.key_package.identifier())
    }
    /// The group spend-authorizing public key `ak`, 32-byte hex.
    pub fn group_key_hex(&self) -> String {
        hex::encode(self.group_key.serialize().expect("group key serializes"))
    }
    /// The participant's public verifying share, 32-byte hex.
    pub fn verifying_share_hex(&self) -> String {
        hex::encode(
            self.key_package
                .verifying_share()
                .serialize()
                .expect("verifying share serializes"),
        )
    }
    /// Build the shared Orchard vault view from the group key and `nk`/`rivk`.
    pub fn vault(&self, nk_hex: String, rivk_hex: String) -> Result<VaultView, FfiError> {
        let nk = arr32(&hexb(&nk_hex)?)?;
        let rivk = arr32(&hexb(&rivk_hex)?)?;
        let ak: [u8; 32] = self
            .group_key
            .serialize()
            .map_err(|e| FfiError::Frost(e.to_string()))?
            .try_into()
            .map_err(|_| FfiError::Setup("bad ak".into()))?;
        let vault =
            build_vault(ak, nk, rivk).ok_or_else(|| FfiError::Setup("invalid nk/rivk".into()))?;
        Ok(VaultView {
            fvk_hex: hex::encode(vault.fvk.to_bytes()),
            orchard_address_hex: hex::encode(vault.orchard_address),
        })
    }
}

/// Run the in-process 3-party, threshold-2 DKG and return each participant's
/// opaque share. (Network-dispersed ceremony round objects are a thin extension
/// of the same `frost-core` DKG; not exposed here.)
#[uniffi::export]
pub fn run_dkg(identifiers: Vec<u16>) -> Result<Vec<Arc<Share>>, FfiError> {
    if identifiers.len() != 3 {
        return Err(FfiError::Setup("expected exactly 3 identifiers".into()));
    }
    let c = crate::ceremony::run(&mut rand::rngs::OsRng).map_err(FfiError::from)?;
    Ok(c.participants
        .into_iter()
        .map(|p| {
            Arc::new(Share {
                key_package: p.key_package,
                public: c.public.clone(),
                group_key: c.group_key.clone(),
            })
        })
        .collect())
}

/// Choose a valid `(nk, rivk)` pair for the given group key (test/operator aid).
#[uniffi::export]
pub fn choose_viewing_material(ak_hex: String) -> Result<VaultView, FfiError> {
    let ak = arr32(&hexb(&ak_hex)?)?;
    let (nk, rivk) = default_viewing_material(ak, &mut rand::rngs::OsRng);
    let vault = build_vault(ak, nk, rivk).ok_or_else(|| FfiError::Setup("no valid pair".into()))?;
    // Returns the viewing material indirectly via the address; nk/rivk are view-level.
    Ok(VaultView {
        fvk_hex: format!(
            "{}{}{}",
            hex::encode(ak),
            hex::encode(nk),
            hex::encode(rivk)
        ),
        orchard_address_hex: hex::encode(vault.orchard_address),
    })
}

// ---------- Session (coordinator view) ----------

/// Coordinator-side signing session: message (sighash), PCZT alpha, group key,
/// public package. Holds no secret.
#[derive(uniffi::Object)]
pub struct Session {
    message: [u8; 32],
    alpha: Scalar,
    group_key: VerifyingKey<P>,
    public: PublicKeyPackage<P>,
}

fn group_key_from_hex(hexstr: &str) -> Result<VerifyingKey<P>, FfiError> {
    VerifyingKey::<P>::deserialize(&hexb(hexstr)?).map_err(|e| FfiError::Frost(e.to_string()))
}

#[uniffi::export]
impl Session {
    /// A coordinator session. `alpha` is the PCZT spend randomizer (32-byte hex);
    /// `message` is the shielded SIGHASH (32-byte hex). Holds no secret.
    #[uniffi::constructor]
    pub fn new(
        message_hex: String,
        alpha_hex: String,
        share: Arc<Share>,
    ) -> Result<Arc<Self>, FfiError> {
        let message = arr32(&hexb(&message_hex)?)?;
        let alpha = curve::scalar_from_bytes(&arr32(&hexb(&alpha_hex)?)?)
            .map_err(|e| FfiError::Curve(e.to_string()))?;
        Ok(Arc::new(Session {
            message,
            alpha,
            group_key: share.group_key.clone(),
            public: share.public.clone(),
        }))
    }

    /// The randomized group key `rk = ak + alpha·G`, 32-byte hex. Must equal the
    /// PCZT spend's `rk`.
    pub fn randomized_group_key_hex(&self) -> String {
        let ak: [u8; 32] = self
            .group_key
            .serialize()
            .expect("serialize")
            .try_into()
            .expect("32 bytes");
        hex::encode(curve::derive_rk(&ak, &self.alpha).expect("valid"))
    }

    /// Build the signing package from the participants' commitments (each 32+ bytes).
    pub fn build_package(&self, commitments: Vec<Vec<u8>>) -> Result<Vec<u8>, FfiError> {
        let mut map = std::collections::BTreeMap::new();
        for (i, c) in commitments.iter().enumerate() {
            let id = Identifier::<P>::try_from((i as u16) + 1)
                .map_err(|e| FfiError::Setup(e.to_string()))?;
            let comm = round1::SigningCommitments::<P>::deserialize(c)
                .map_err(|e| FfiError::Frost(e.to_string()))?;
            map.insert(id, comm);
        }
        let pkg = crate::sign::build_signing_package(&map, &self.message);
        pkg.serialize().map_err(|e| FfiError::Frost(e.to_string()))
    }

    /// Aggregate signature shares (each from `Signer::sign`) into the final signature.
    pub fn aggregate(&self, package: Vec<u8>, shares: Vec<Vec<u8>>) -> Result<Vec<u8>, FfiError> {
        let pkg = SigningPackage::<P>::deserialize(&package)
            .map_err(|e| FfiError::Frost(e.to_string()))?;
        let mut map = std::collections::BTreeMap::new();
        for (i, s) in shares.iter().enumerate() {
            let id = Identifier::<P>::try_from((i as u16) + 1)
                .map_err(|e| FfiError::Setup(e.to_string()))?;
            let sh = round2::SignatureShare::<P>::deserialize(s)
                .map_err(|e| FfiError::Frost(e.to_string()))?;
            map.insert(id, sh);
        }
        let sig: Signature<P> = crate::sign::aggregate(
            &pkg,
            &map,
            &self.public,
            &crate::sign::Session::new([0u8; 32], self.message, self.alpha, self.group_key.clone()),
        )
        .map_err(FfiError::from)?;
        Ok(sig
            .serialize()
            .map_err(|e| FfiError::Frost(e.to_string()))?)
    }

    /// Build the signing package with **explicit** participant identifiers.
    /// Needed when the local signers are not `1..n` (e.g. participants 01 and 03).
    pub fn build_package_with_ids(
        &self,
        ids: Vec<u16>,
        commitments: Vec<Vec<u8>>,
    ) -> Result<Vec<u8>, FfiError> {
        if ids.len() != commitments.len() {
            return Err(FfiError::Setup("ids/commitments length mismatch".into()));
        }
        let mut map = std::collections::BTreeMap::new();
        for (id_num, c) in ids.iter().zip(commitments.iter()) {
            let id =
                Identifier::<P>::try_from(*id_num).map_err(|e| FfiError::Setup(e.to_string()))?;
            let comm = round1::SigningCommitments::<P>::deserialize(c)
                .map_err(|e| FfiError::Frost(e.to_string()))?;
            map.insert(id, comm);
        }
        let pkg = crate::sign::build_signing_package(&map, &self.message);
        pkg.serialize().map_err(|e| FfiError::Frost(e.to_string()))
    }

    /// Aggregate signature shares with **explicit** participant identifiers.
    pub fn aggregate_with_ids(
        &self,
        ids: Vec<u16>,
        package: Vec<u8>,
        shares: Vec<Vec<u8>>,
    ) -> Result<Vec<u8>, FfiError> {
        if ids.len() != shares.len() {
            return Err(FfiError::Setup("ids/shares length mismatch".into()));
        }
        let pkg = SigningPackage::<P>::deserialize(&package)
            .map_err(|e| FfiError::Frost(e.to_string()))?;
        let mut map = std::collections::BTreeMap::new();
        for (id_num, s) in ids.iter().zip(shares.iter()) {
            let id =
                Identifier::<P>::try_from(*id_num).map_err(|e| FfiError::Setup(e.to_string()))?;
            let sh = round2::SignatureShare::<P>::deserialize(s)
                .map_err(|e| FfiError::Frost(e.to_string()))?;
            map.insert(id, sh);
        }
        let sig: Signature<P> = crate::sign::aggregate(
            &pkg,
            &map,
            &self.public,
            &crate::sign::Session::new([0u8; 32], self.message, self.alpha, self.group_key.clone()),
        )
        .map_err(FfiError::from)?;
        Ok(sig
            .serialize()
            .map_err(|e| FfiError::Frost(e.to_string()))?)
    }

    /// Verify the final signature against `rk` (32-byte hex).
    pub fn verify_final(&self, signature: Vec<u8>, rk_hex: String) -> Result<bool, FfiError> {
        let rk = arr32(&hexb(&rk_hex)?)?;
        let sig =
            Signature::<P>::deserialize(&signature).map_err(|e| FfiError::Frost(e.to_string()))?;
        Ok(crate::sign::verify_final(&self.message, &sig, &rk).is_ok())
    }
}

// ---------- Signer (holds nonces; never exported) ----------

/// A participant's per-session signer. Round-1 nonces are created by `commit`
/// and consumed exactly once by `sign`; neither is ever exported.
#[derive(uniffi::Object)]
pub struct Signer {
    key_package: KeyPackage<P>,
    group_key: VerifyingKey<P>,
    state: Mutex<SignerState>,
}

enum SignerState {
    Idle,
    Committed(Option<round1::SigningNonces<P>>),
    Signed,
}

#[uniffi::export]
impl Signer {
    /// Create a signer for a participant (the opaque [`Share`]) for this session.
    #[uniffi::constructor]
    pub fn new(share: Arc<Share>) -> Arc<Self> {
        Arc::new(Signer {
            key_package: share.key_package.clone(),
            group_key: share.group_key.clone(),
            state: Mutex::new(SignerState::Idle),
        })
    }

    /// Round 1: create fresh nonces (kept internally) and return the commitment.
    pub fn commit(&self) -> Result<Vec<u8>, FfiError> {
        let mut st = self
            .state
            .lock()
            .map_err(|_| FfiError::State("poisoned".into()))?;
        match &*st {
            SignerState::Idle => {}
            _ => return Err(FfiError::State("commit already called".into())),
        }
        let (nonces, comms) =
            round1::commit(self.key_package.signing_share(), &mut rand::rngs::OsRng);
        *st = SignerState::Committed(Some(nonces));
        Ok(comms
            .serialize()
            .map_err(|e| FfiError::Frost(e.to_string()))?)
    }

    /// Round 2 with the explicit PCZT alpha (the signer must use the PCZT alpha).
    ///
    /// **Unsafe on its own:** it does not check what the signing package signs.
    /// Prefer [`Signer::sign_with_alpha_checked`], which refuses a package whose
    /// message is not the sighash the signer inspected and the user approved.
    pub fn sign_with_alpha(
        &self,
        package: Vec<u8>,
        alpha_hex: String,
    ) -> Result<Vec<u8>, FfiError> {
        let mut st = self
            .state
            .lock()
            .map_err(|_| FfiError::State("poisoned".into()))?;
        let nonces = match &mut *st {
            SignerState::Committed(opt) => opt
                .take()
                .ok_or_else(|| FfiError::State("nonces already used".into()))?,
            _ => return Err(FfiError::State("sign before commit".into())),
        };
        *st = SignerState::Signed;
        let pkg = SigningPackage::<P>::deserialize(&package)
            .map_err(|e| FfiError::Frost(e.to_string()))?;
        let alpha = curve::scalar_from_bytes(&arr32(&hexb(&alpha_hex)?)?)
            .map_err(|e| FfiError::Curve(e.to_string()))?;
        let share =
            crate::sign::round2(&pkg, &nonces, &self.key_package, alpha).map_err(FfiError::from)?;
        Ok(share.serialize())
    }

    /// Round 2, gated on the package message.
    ///
    /// The signer re-derives nothing from the coordinator here: the caller passes
    /// the SIGHASH it obtained from its own PCZT inspection, and this method
    /// refuses to sign if the coordinator's `SigningPackage.message` differs.
    /// The one-shot nonce is still consumed at most once.
    pub fn sign_with_alpha_checked(
        &self,
        package: Vec<u8>,
        alpha_hex: String,
        expected_sighash_hex: String,
    ) -> Result<Vec<u8>, FfiError> {
        let expected = arr32(&hexb(&expected_sighash_hex)?)?;
        let pkg = SigningPackage::<P>::deserialize(&package)
            .map_err(|e| FfiError::Frost(e.to_string()))?;
        if pkg.message().as_slice() != expected.as_slice() {
            return Err(FfiError::Approval(format!(
                "signing package message {} does not match the approved sighash {}",
                hex::encode(pkg.message()),
                hex::encode(expected)
            )));
        }
        self.sign_with_alpha(package, alpha_hex)
    }

    /// Verify a signature share (per-share check) against the randomized share/key.
    pub fn verify_share(
        &self,
        package: Vec<u8>,
        share: Vec<u8>,
        verifying_share_hex: String,
        alpha_hex: String,
    ) -> Result<bool, FfiError> {
        let pkg = SigningPackage::<P>::deserialize(&package)
            .map_err(|e| FfiError::Frost(e.to_string()))?;
        let share = round2::SignatureShare::<P>::deserialize(&share)
            .map_err(|e| FfiError::Frost(e.to_string()))?;
        let vs = VerifyingShare::<P>::deserialize(&hexb(&verifying_share_hex)?)
            .map_err(|e| FfiError::Frost(e.to_string()))?;
        let alpha = curve::scalar_from_bytes(&arr32(&hexb(&alpha_hex)?)?)
            .map_err(|e| FfiError::Curve(e.to_string()))?;
        let id = *self.key_package.identifier();
        Ok(crate::sign::verify_share(&pkg, id, &share, &vs, &self.group_key, alpha).is_ok())
    }
}

// ---------- PCZT parsing ----------

#[derive(uniffi::Record, Clone)]
pub struct SpendView {
    /// `"orchard"` or `"ironwood"`.
    pub pool: String,
    pub action_index: u32,
    pub alpha_hex: String,
    pub rk_hex: String,
    pub nullifier_hex: String,
    pub value: Option<u64>,
}

#[derive(uniffi::Record, Clone)]
pub struct PcztParsed {
    pub sighash_hex: String,
    pub spends: Vec<SpendView>,
}

/// Parse a PCZT (exact SDK revision), extract Orchard spends, and verify
/// `rk == ak + alpha·G` for each. Returns the shielded SIGHASH too.
#[uniffi::export]
pub fn parse_pczt(pczt_bytes: Vec<u8>, ak_hex: String) -> Result<PcztParsed, FfiError> {
    let ak = arr32(&hexb(&ak_hex)?)?;
    let parsed = crate::pczt::parse_orchard_spends(&pczt_bytes, ak).map_err(FfiError::from)?;
    Ok(PcztParsed {
        sighash_hex: hex::encode(parsed.sighash),
        spends: parsed
            .spends
            .into_iter()
            .map(|s| SpendView {
                pool: s.pool.to_string(),
                action_index: s.action_index,
                alpha_hex: hex::encode(s.alpha),
                rk_hex: hex::encode(s.rk),
                nullifier_hex: hex::encode(s.nullifier),
                value: s.value,
            })
            .collect(),
    })
}

/// Verify `rk == ak + alpha·G` (all 32-byte hex).
#[uniffi::export]
pub fn verify_rk(ak_hex: String, alpha_hex: String, rk_hex: String) -> Result<bool, FfiError> {
    let ak = arr32(&hexb(&ak_hex)?)?;
    let alpha = arr32(&hexb(&alpha_hex)?)?;
    let rk = arr32(&hexb(&rk_hex)?)?;
    Ok(crate::pczt::verify_rk(ak, alpha, &rk).is_ok())
}

// ---------- signer-side transaction review ----------

/// One output as the signer sees it, extracted from the PCZT itself.
#[derive(uniffi::Record, Clone)]
pub struct SignerOutputView {
    /// `"orchard"` or `"ironwood"`.
    pub pool: String,
    pub action_index: u32,
    /// Raw Orchard address (`d ‖ pk_d`), 43-byte hex.
    pub recipient_hex: String,
    pub value_zat: u64,
    /// Memo text when recoverable, empty otherwise.
    pub memo: String,
    /// Whether `memo` is the real memo (decrypted from the output note).
    pub memo_known: bool,
    /// Output pays the vault's own address (change), as supplied by the caller.
    pub is_change: bool,
    /// The PCZT's `user_address` hint. Display only — never trusted.
    pub user_address: String,
}

/// One spend as the signer sees it.
#[derive(uniffi::Record, Clone)]
pub struct SignerSpendView {
    pub pool: String,
    pub action_index: u32,
    pub alpha_hex: String,
    pub rk_hex: String,
    pub nullifier_hex: String,
    pub value_zat: Option<u64>,
    /// `rk == ak + alpha·G` for the vault key the caller supplied.
    pub ours: bool,
}

/// Everything a signer must see before approving, derived only from the PCZT.
#[derive(uniffi::Record, Clone)]
pub struct SignerTxView {
    /// Approved intent hash: `SHA-256("zkf-frost-tx-intent-v2" ‖ canonical)`.
    pub intent_hash_hex: String,
    /// The shielded SIGHASH the FROST signature will cover.
    pub sighash_hex: String,
    /// `mainnet`, `testnet` (ZIP-32 coin type) — see `coin_type` for the raw value.
    pub network: String,
    pub vault_ak_hex: String,
    /// The single payment recipient (raw address hex) when there is exactly one.
    pub recipient: String,
    /// Sum of non-change outputs, zatoshi.
    pub amount_zat: u64,
    /// `Σ inputs − Σ outputs`, computed locally.
    pub fee_zat: u64,
    /// Memo of the single payment when there is exactly one and it is known.
    pub memo: String,
    pub outputs: Vec<SignerOutputView>,
    /// Non-empty ⇒ the signer must refuse: something could not be verified.
    pub unknown_outputs: Vec<String>,
    pub spends: Vec<SignerSpendView>,
    pub coin_type: u32,
    pub consensus_branch_id: u32,
    pub tx_version: u32,
    /// Sum of change outputs, zatoshi.
    pub change_zat: u64,
    /// Any value-moving output whose memo could not be decrypted.
    pub memo_unknown: bool,
    /// `unknown_outputs.is_empty() && !outputs.is_empty()`.
    pub signable: bool,
    /// The human-readable review text (same text on every device).
    pub summary: String,
}

/// Build the FFI view from an already-inspected intent.
pub(crate) fn signer_view(
    intent: &crate::intent::TransactionIntent,
    spends: &[crate::intent::TxSpend],
) -> SignerTxView {
    let single_payment = intent.single_payment();
    let recipient = single_payment
        .map(|o| hex::encode(o.recipient))
        .unwrap_or_default();
    let amount_zat = single_payment
        .map(|o| o.value_zat)
        .unwrap_or_else(|| intent.payment_total_zat());
    let memo = single_payment
        .map(|o| {
            if o.memo_known {
                o.memo_text()
            } else {
                String::new()
            }
        })
        .unwrap_or_default();
    let memo_unknown = intent
        .outputs
        .iter()
        .any(|o| o.value_zat > 0 && !o.memo_known);

    SignerTxView {
        intent_hash_hex: hex::encode(intent.hash()),
        sighash_hex: hex::encode(intent.sighash),
        network: crate::intent::network_label(intent.coin_type),
        vault_ak_hex: hex::encode(intent.vault_ak),
        recipient,
        amount_zat,
        fee_zat: intent.fee_zat,
        memo,
        outputs: intent
            .outputs
            .iter()
            .map(|o| SignerOutputView {
                pool: o.pool.clone(),
                action_index: o.action_index,
                recipient_hex: hex::encode(o.recipient),
                value_zat: o.value_zat,
                memo: if o.memo_known {
                    o.memo_text()
                } else {
                    String::new()
                },
                memo_known: o.memo_known,
                is_change: o.is_change,
                user_address: o.user_address.clone().unwrap_or_default(),
            })
            .collect(),
        unknown_outputs: intent.unknown_outputs.clone(),
        spends: spends
            .iter()
            .map(|s| SignerSpendView {
                pool: s.pool.clone(),
                action_index: s.action_index,
                alpha_hex: s.alpha.map(hex::encode).unwrap_or_default(),
                rk_hex: hex::encode(s.rk),
                nullifier_hex: hex::encode(s.nullifier),
                value_zat: s.value_zat,
                ours: s.ours,
            })
            .collect(),
        coin_type: intent.coin_type,
        consensus_branch_id: intent.consensus_branch_id,
        tx_version: intent.tx_version,
        change_zat: intent.change_total_zat(),
        memo_unknown,
        signable: intent.is_signable(),
        summary: crate::intent::summary(intent),
    }
}

/// Inspect a PCZT for a signer: recipients, amounts, fee, memo, change, unknown
/// outputs and the sighash — extracted from the PCZT, never from the
/// coordinator's summary. `vault_address_hex` is the vault's own raw Orchard
/// address (43 bytes, hex) used to classify change; pass an empty string to
/// treat every output as a payment.
///
/// `ak_hex` is the vault's `ak` (32 bytes) or its whole full viewing key (96
/// bytes, from which `ak` is taken). Only with the full viewing key can the
/// outputs of a builder PCZT, which carries no `ock`, be read back: recipient,
/// value and memo are recovered with the vault's OVKs.
#[uniffi::export]
pub fn inspect_pczt_for_signer(
    pczt_bytes: Vec<u8>,
    ak_hex: String,
    vault_address_hex: String,
) -> Result<SignerTxView, FfiError> {
    let key = hexb(&ak_hex)?;
    let fvk = if key.len() == 96 {
        let bytes: [u8; 96] = key.clone().try_into().expect("length checked");
        Some(
            orchard::keys::FullViewingKey::from_bytes(&bytes)
                .ok_or_else(|| FfiError::Hex("not a valid Orchard full viewing key".into()))?,
        )
    } else {
        None
    };
    let ak = arr32(if fvk.is_some() { &key[..32] } else { &key })?;
    let vault_address: Option<[u8; 43]> = if vault_address_hex.trim().is_empty() {
        None
    } else {
        let raw =
            hex::decode(vault_address_hex.trim()).map_err(|e| FfiError::Hex(e.to_string()))?;
        let arr: [u8; 43] = raw
            .try_into()
            .map_err(|_| FfiError::Hex("vault Orchard address must be 43 bytes".into()))?;
        if bool::from(orchard::Address::from_raw_address_bytes(&arr).is_none()) {
            return Err(FfiError::Hex(
                "vault address is not a valid Orchard address".into(),
            ));
        }
        Some(arr)
    };

    let review =
        crate::intent::inspect_pczt_for_vault(&pczt_bytes, ak, vault_address, fvk.as_ref())?;
    Ok(signer_view(&review.intent, &review.spends))
}

// ---------- distributed signing request view ----------

/// What a signer sees after `distributedSignPeek`, before deciding.
#[derive(uniffi::Record, Clone)]
pub struct SignRequestView {
    pub request_id: String,
    /// The exact PCZT the coordinator asked to sign.
    pub pczt: Vec<u8>,
    pub intent_hash_hex: String,
    pub initiator: u16,
    pub threshold: u16,
    pub session_id: String,
    pub vault_ak_hex: String,
    // Additive fields: the local, independently derived review.
    pub sighash_hex: String,
    pub summary: String,
    pub fee_zat: u64,
    pub amount_zat: u64,
    pub recipient: String,
    pub memo: String,
    pub outputs: Vec<SignerOutputView>,
    pub unknown_outputs: Vec<String>,
    pub signable: bool,
}

// ---------- Route D to the app: prove + extract ----------

#[derive(uniffi::Record, Clone)]
pub struct ExtractedTx {
    pub tx_bytes: Vec<u8>,
    pub txid_hex: String,
    pub circuit: String,
}

/// Generate the real Orchard Halo2 proofs for a fully FROST-signed PCZT and run
/// the official PCZT transaction extractor. Returns the serialized transaction.
#[uniffi::export]
pub fn prove_and_extract(pczt_bytes: Vec<u8>) -> Result<ExtractedTx, FfiError> {
    let r = crate::route_d::prove_and_extract(&pczt_bytes)?;
    Ok(ExtractedTx {
        tx_bytes: r.tx_bytes,
        txid_hex: hex::encode(r.txid),
        circuit: r.circuit.to_string(),
    })
}
