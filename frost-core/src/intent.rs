//! Canonical transaction intent, extracted **by the signer** from the PCZT.
//!
//! The coordinator is untrusted. Everything the user approves is derived here
//! from the PCZT bytes, never from a message the coordinator sent:
//!
//! - every Orchard/Ironwood output: recipient (raw 43-byte Orchard address),
//!   value in zatoshi, memo (when recoverable) and change flag;
//! - every spend: nullifier, `rk`, `alpha` and whether `rk == ak + alpha·G` for
//!   *our* vault key (a spend that fails that check belongs to somebody else);
//! - the fee, computed as `Σ inputs − Σ outputs`, never taken from a claim;
//! - the shielded SIGHASH the FROST signature will actually cover;
//! - the network context (ZIP-32 coin type + consensus branch id) and the tx
//!   version, which are also folded into the hash.
//!
//! The intent is then hashed with a documented domain separation, and that hash
//! is what a user approves. Signing refuses whenever any of the above is
//! missing, redacted, or inconsistent ("unknown output"), so a coordinator
//! cannot make a signer approve a summary that differs from the bytes it signs.
//!
//! Why the memo may be unknown: a Zcash output note is encrypted to the
//! recipient. A signer can only read it if the constructor left the outgoing
//! cipher key (`ock`) in the PCZT (`OvkPolicy::Sender`, what our wallet uses).
//! When it is absent the memo cannot be displayed, and for a value-moving output
//! that is a refusal condition. The SIGHASH nevertheless commits to the exact
//! ciphertexts, so the approved hash still binds the memo bytes even when they
//! cannot be shown.

use std::cell::RefCell;

use ff::PrimeField;
use orchard::keys::{FullViewingKey, OutgoingViewingKey, Scope};
use orchard::note_encryption::{IronwoodDomain, OrchardDomain};
use zcash_note_encryption::{try_output_recovery_with_ock, OutgoingCipherKey};
use pczt::roles::signer::Signer;
use pczt::roles::verifier::{OrchardError, Verifier};
use pczt::Pczt;
use sha2::{Digest, Sha256};

use crate::error::Error;
use crate::uniffi_api::FfiError;

/// Domain separation for the canonical intent encoding.
pub const INTENT_DOMAIN: &[u8] = b"zkf-frost-tx-intent-v2";
/// Version byte inside the canonical encoding (bump with `INTENT_DOMAIN`).
pub const INTENT_VERSION: u8 = 2;
/// Domain separation for the deterministic signing-session id.
pub const SESSION_DOMAIN: &[u8] = b"zkf-frost-sign-session-v1";

const POOL_ORCHARD: u8 = 0;
const POOL_IRONWOOD: u8 = 1;

fn pool_tag(pool: &str) -> u8 {
    if pool == "ironwood" {
        POOL_IRONWOOD
    } else {
        POOL_ORCHARD
    }
}

fn push_u32(buf: &mut Vec<u8>, v: u32) {
    buf.extend_from_slice(&v.to_be_bytes());
}
fn push_u64(buf: &mut Vec<u8>, v: u64) {
    buf.extend_from_slice(&v.to_be_bytes());
}
fn push_bytes(buf: &mut Vec<u8>, b: &[u8]) {
    push_u32(buf, b.len() as u32);
    buf.extend_from_slice(b);
}

/// One output the signer will see and approve.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TxOutput {
    /// `"orchard"` or `"ironwood"`.
    pub pool: String,
    /// Action index inside that bundle (stable ordering).
    pub action_index: u32,
    /// Raw Orchard address, 43 bytes (`d ‖ pk_d`).
    pub recipient: [u8; 43],
    /// Value in zatoshi.
    pub value_zat: u64,
    /// Memo plaintext (512 bytes) when it could be recovered and verified.
    pub memo: Vec<u8>,
    /// Whether `memo` is the real memo of this output.
    pub memo_known: bool,
    /// Output pays the vault's own address (passed by the caller), i.e. change.
    pub is_change: bool,
    /// The PCZT's own `user_address` hint (display only, never trusted).
    pub user_address: Option<String>,
}

impl TxOutput {
    /// The memo as displayable text: UTF-8 up to the first NUL, lossy.
    pub fn memo_text(&self) -> String {
        // ZIP 302: a first byte above 0xF4 marks a memo that is not UTF-8 text.
        // 0xF6 followed by zeros is "no memo"; anything else is shown as bytes
        // rather than as mojibake.
        match self.memo.first() {
            Some(0xF6) if self.memo[1..].iter().all(|b| *b == 0) => return String::new(),
            Some(b) if *b > 0xF4 => {
                let end = self.memo.iter().rposition(|b| *b != 0).map_or(0, |i| i + 1);
                return format!("binary memo, {end} bytes: {}", hex::encode(&self.memo[..end.min(16)]));
            }
            _ => {}
        }
        let end = self
            .memo
            .iter()
            .position(|b| *b == 0)
            .unwrap_or(self.memo.len());
        String::from_utf8_lossy(&self.memo[..end])
            .trim_end()
            .to_string()
    }
}

/// One spend the signer inspected.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TxSpend {
    pub pool: String,
    pub action_index: u32,
    /// The PCZT spend randomizer `alpha`, if present.
    pub alpha: Option<[u8; 32]>,
    /// The randomized verification key `rk`.
    pub rk: [u8; 32],
    pub nullifier: [u8; 32],
    pub value_zat: Option<u64>,
    /// `rk == ak + alpha·G` for the vault key the caller supplied.
    pub ours: bool,
}

/// The canonical, signer-derived intent of a PCZT.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TransactionIntent {
    /// The vault's `ak` the inspection was performed against.
    pub vault_ak: [u8; 32],
    /// ZIP-32 coin type from the PCZT (`133` mainnet, `1` testnet/regtest).
    pub coin_type: u32,
    /// Consensus branch id the transaction commits to in its sighash.
    pub consensus_branch_id: u32,
    /// Transaction version from the PCZT global fields.
    pub tx_version: u32,
    /// The shielded SIGHASH the FROST signature covers.
    pub sighash: [u8; 32],
    pub outputs: Vec<TxOutput>,
    /// Fee in zatoshi, `Σ inputs − Σ outputs`, computed locally.
    pub fee_zat: u64,
    /// Anything the signer cannot verify. Non-empty ⇒ signing is refused.
    pub unknown_outputs: Vec<String>,
}

impl TransactionIntent {
    /// Canonical, deterministic byte encoding. Layout (all integers big-endian,
    /// byte strings length-prefixed with a `u32`):
    ///
    /// ```text
    /// u8   version (= 2)
    /// 32   vault_ak
    /// u32  coin_type
    /// u32  consensus_branch_id
    /// u32  tx_version
    /// 32   sighash
    /// u64  fee_zat
    /// u32  output_count, then per output:
    ///      u8 pool_tag (0 orchard, 1 ironwood)
    ///      u32 action_index
    ///      43 recipient
    ///      u64 value_zat
    ///      u8  memo_known
    ///      bytes memo
    ///      u8  is_change
    ///      bytes user_address (empty when absent)
    /// u32  unknown_count, then per entry: bytes reason
    /// ```
    pub fn canonical_bytes(&self) -> Vec<u8> {
        let mut b = Vec::with_capacity(256);
        b.push(INTENT_VERSION);
        b.extend_from_slice(&self.vault_ak);
        push_u32(&mut b, self.coin_type);
        push_u32(&mut b, self.consensus_branch_id);
        push_u32(&mut b, self.tx_version);
        b.extend_from_slice(&self.sighash);
        push_u64(&mut b, self.fee_zat);
        push_u32(&mut b, self.outputs.len() as u32);
        for o in &self.outputs {
            b.push(pool_tag(&o.pool));
            push_u32(&mut b, o.action_index);
            b.extend_from_slice(&o.recipient);
            push_u64(&mut b, o.value_zat);
            b.push(u8::from(o.memo_known));
            push_bytes(&mut b, &o.memo);
            b.push(u8::from(o.is_change));
            push_bytes(&mut b, o.user_address.as_deref().unwrap_or("").as_bytes());
        }
        push_u32(&mut b, self.unknown_outputs.len() as u32);
        for u in &self.unknown_outputs {
            push_bytes(&mut b, u.as_bytes());
        }
        b
    }

    /// `SHA-256(INTENT_DOMAIN ‖ canonical_bytes())`.
    pub fn hash(&self) -> [u8; 32] {
        let mut h = Sha256::new();
        h.update(INTENT_DOMAIN);
        h.update(self.canonical_bytes());
        h.finalize().into()
    }

    pub fn hash_hex(&self) -> String {
        hex::encode(self.hash())
    }

    /// Signing is allowed only when every output is fully understood.
    pub fn is_signable(&self) -> bool {
        self.unknown_outputs.is_empty() && !self.outputs.is_empty()
    }

    /// Outputs that pay somebody else (not the vault's change address).
    pub fn payments(&self) -> Vec<&TxOutput> {
        self.outputs.iter().filter(|o| !o.is_change).collect()
    }

    /// Sum of the payments.
    pub fn payment_total_zat(&self) -> u64 {
        self.payments().iter().map(|o| o.value_zat).sum()
    }

    /// Sum of the change outputs.
    pub fn change_total_zat(&self) -> u64 {
        self.outputs
            .iter()
            .filter(|o| o.is_change)
            .map(|o| o.value_zat)
            .sum()
    }

    /// The single payment, when there is exactly one.
    pub fn single_payment(&self) -> Option<&TxOutput> {
        let p = self.payments();
        if p.len() == 1 {
            Some(p[0])
        } else {
            None
        }
    }

    /// The randomizer shared by every spend this vault authorised.
    ///
    /// A payment may spend several notes from the same vault. Each spend carries
    /// its own `alpha`, and one FROST signature is valid for every action only
    /// when they all use the same randomizer (the same `rk = ak + alpha·G`).
    /// Returns that shared alpha; `None` when there is no own spend or when the
    /// own spends disagree.
    pub fn single_own_spend_alpha(&self, spends: &[TxSpend]) -> Option<[u8; 32]> {
        let mut alphas = spends.iter().filter(|s| s.ours).filter_map(|s| s.alpha);
        let first = alphas.next()?;
        if alphas.all(|a| a == first) {
            Some(first)
        } else {
            None
        }
    }

    /// Deterministic session id: `SHA-256(SESSION_DOMAIN ‖ intent_hash ‖ alpha)`.
    /// A coordinator cannot swap the PCZT or the randomizer inside one session
    /// without the recomputed id disagreeing.
    pub fn session_id(&self, alpha: &[u8; 32]) -> [u8; 32] {
        let mut h = Sha256::new();
        h.update(SESSION_DOMAIN);
        h.update(self.hash());
        h.update(alpha);
        h.finalize().into()
    }
}

/// Result of inspecting a PCZT: intent, spends, and derived context.
#[derive(Clone, Debug)]
pub struct PcztReview {
    pub intent: TransactionIntent,
    pub spends: Vec<TxSpend>,
    /// The randomizer shared by every spend this vault authorised. `None` when
    /// there is no own spend or when the own spends use different randomizers.
    pub single_alpha: Option<[u8; 32]>,
}

/// ZIP-32 coin type → display label. `1` is shared by testnet and regtest in
/// ZIP-32, so it is reported as `"testnet"` and `coin_type` is always exposed.
pub fn network_label(coin_type: u32) -> String {
    match coin_type {
        133 => "mainnet".to_string(),
        1 => "testnet".to_string(),
        other => format!("unknown-coin-type-{other}"),
    }
}

/// Human name of a consensus branch id (from `zcash_protocol`'s table).
pub fn branch_name(branch_id: u32) -> String {
    match branch_id {
        0 => "sprout".to_string(),
        0x5ba8_1b19 => "overwinter".to_string(),
        0x76b8_09bb => "sapling".to_string(),
        0x2bb4_0e60 => "blossom".to_string(),
        0xf5b9_230b => "heartwood".to_string(),
        0xe9ff_75a6 => "canopy".to_string(),
        0xc2d6_d0b4 => "nu5".to_string(),
        0xc8e7_1055 => "nu6".to_string(),
        0x4dec_4df0 => "nu6.1".to_string(),
        0x5437_f330 => "nu6.2".to_string(),
        0x37a5_165b => "nu6.3".to_string(),
        0x7719_0ad9 => "nu7".to_string(),
        0x42e1_3092 => "nu8".to_string(),
        other => format!("unknown-{other:08x}"),
    }
}

struct CollectedOutput {
    pool: &'static str,
    action_index: u32,
    recipient: Option<[u8; 43]>,
    value_zat: Option<u64>,
    memo: Option<[u8; 512]>,
    user_address: Option<String>,
    note_recovered: bool,
    recovered_recipient: Option<[u8; 43]>,
    recovered_value: Option<u64>,
}

struct CollectedSpend {
    pool: &'static str,
    action_index: u32,
    alpha: Option<[u8; 32]>,
    rk: [u8; 32],
    nullifier: [u8; 32],
    value_zat: Option<u64>,
    ours: bool,
}

fn action_index_to_u32(i: usize) -> u32 {
    u32::try_from(i).unwrap_or(u32::MAX)
}

/// Inspect a PCZT **without trusting the coordinator**.
///
/// `ak` is the vault's spend-authorizing group key (32-byte encoding) and
/// `vault_address` the vault's own raw Orchard address (43 bytes) used to
/// classify change. Both come from the caller's own share/state, never from the
/// signing request.
pub fn inspect_pczt(
    pczt_bytes: &[u8],
    ak: [u8; 32],
    vault_address: Option<[u8; 43]>,
) -> Result<PcztReview, FfiError> {
    inspect_pczt_for_vault(pczt_bytes, ak, vault_address, None)
}

/// [`inspect_pczt`] for a signer that also holds the vault's full viewing key.
///
/// A PCZT from the wallet's builder carries no `ock`, so the only way to read
/// an output back (recipient, value and memo) is the sender-side recovery with
/// the OVK it was encrypted under. The wallet sends with the vault's external
/// OVK and pays change with its internal OVK to its internal address; both are
/// tried, and the internal address also counts as change. `fvk` must be
/// derived from the caller's own share, never taken from the request.
pub fn inspect_pczt_for_vault(
    pczt_bytes: &[u8],
    ak: [u8; 32],
    vault_address: Option<[u8; 43]>,
    fvk: Option<&FullViewingKey>,
) -> Result<PcztReview, FfiError> {
    let ovks: Vec<OutgoingViewingKey> = fvk
        .map(|f| vec![f.to_ovk(Scope::External), f.to_ovk(Scope::Internal)])
        .unwrap_or_default();
    let internal_address =
        fvk.map(|f| f.address_at(0u32, Scope::Internal).to_raw_address_bytes());
    let pczt = Pczt::parse(pczt_bytes).map_err(|e| FfiError::Pczt(format!("parse: {e}")))?;

    // Global context, read before the Verifier consumes the PCZT.
    let coin_type = *pczt.global().coin_type();
    let consensus_branch_id = *pczt.global().consensus_branch_id();
    let tx_version = *pczt.global().tx_version();
    let transparent_inputs = pczt.transparent().inputs().len();
    let transparent_outputs = pczt.transparent().outputs().len();
    let sapling_spends = pczt.sapling().spends().len();
    let sapling_outputs = pczt.sapling().outputs().len();

    let outputs_cell = RefCell::new(Vec::<CollectedOutput>::new());
    let spends_cell = RefCell::new(Vec::<CollectedSpend>::new());

    let collect =
        |pool: &'static str, bundle: &orchard::pczt::Bundle| -> Result<(), OrchardError<String>> {
            let version = *bundle.bundle_version();
            for (idx, action) in bundle.actions().iter().enumerate() {
                let action_index = action_index_to_u32(idx);

                // ---- spend half ----
                let spend = action.spend();
                let alpha = spend.alpha().map(|a| a.to_repr());
                let rk: [u8; 32] = spend.rk().into();
                let nullifier: [u8; 32] = spend.nullifier().to_bytes();
                let value = spend.value().map(|v| v.inner());
                let ours = match alpha {
                    Some(a) => crate::pczt::verify_rk(ak, a, &rk).is_ok(),
                    None => false,
                };
                spends_cell.borrow_mut().push(CollectedSpend {
                    pool,
                    action_index,
                    alpha,
                    rk,
                    nullifier,
                    value_zat: value,
                    ours,
                });

                // ---- output half ----
                let out = action.output();
                let recipient = out.recipient().map(|a| a.to_raw_address_bytes());
                let value = out.value().map(|v| v.inner());
                let user_address = out.user_address().clone();

                // Recover the note (recipient, value and memo): from the outgoing
                // cipher key when the constructor left it, else with the vault's own
                // OVKs. This is the only way a signer can read the memo; it also
                // cross-checks the plaintext fields above.
                let mut memo = None;
                let mut recovered_recipient = None;
                let mut recovered_value = None;
                let mut note_recovered = false;
                // `ock` is the outgoing *cipher* key of this one output (derived by
                // the constructor from its OVK, cv and cmx), so it decrypts
                // `out_ciphertext` directly; it is not an OVK.
                if let Some(ock) = out.ock() {
                    let ock = OutgoingCipherKey(ock.0);
                    let out_ciphertext = &out.encrypted_note().out_ciphertext;
                    let recovered = match pool {
                        "ironwood" => try_output_recovery_with_ock(
                            &IronwoodDomain::for_pczt_action(action),
                            &ock,
                            action,
                            out_ciphertext,
                        ),
                        _ => try_output_recovery_with_ock(
                            &OrchardDomain::for_pczt_action(action),
                            &ock,
                            action,
                            out_ciphertext,
                        ),
                    };
                    if let Some((note, addr, m)) = recovered {
                        note_recovered = true;
                        recovered_recipient = Some(addr.to_raw_address_bytes());
                        recovered_value = Some(note.value().inner());
                        memo = Some(m);
                    }
                }
                if !note_recovered {
                    let recovered = ovks.iter().find_map(|ovk| {
                        action
                            .recover_output_with_ovk(ovk, version)
                            .ok()
                            .flatten()
                    });
                    if let Some((note, addr, m)) = recovered {
                        note_recovered = true;
                        recovered_recipient = Some(addr.to_raw_address_bytes());
                        recovered_value = Some(note.value().inner());
                        memo = Some(m);
                    }
                }

                outputs_cell.borrow_mut().push(CollectedOutput {
                    pool,
                    action_index,
                    recipient,
                    value_zat: value,
                    memo,
                    user_address,
                    note_recovered,
                    recovered_recipient,
                    recovered_value,
                });
            }
            Ok(())
        };

    let map_err = |e: OrchardError<String>| match e {
        OrchardError::Custom(s) => FfiError::Pczt(s),
        other => FfiError::Pczt(format!("{other:?}")),
    };

    let verified = Verifier::new(pczt)
        .with_orchard::<String, _>(|b| collect("orchard", b))
        .map_err(map_err)?
        .with_ironwood::<String, _>(|b| collect("ironwood", b))
        .map_err(map_err)?;

    let pczt = verified.finish();
    let sighash: [u8; 32] = Signer::new(pczt)
        .map_err(|e| FfiError::Pczt(format!("signer: {e:?}")))?
        .shielded_sighash();

    let collected_outputs = outputs_cell.into_inner();
    let collected_spends = spends_cell.into_inner();

    if collected_spends.iter().filter(|s| s.ours).count() == 0 {
        return Err(FfiError::Pczt(
            "PCZT has no Orchard/Ironwood spend authorized by this vault".into(),
        ));
    }

    let mut unknown: Vec<String> = Vec::new();
    if transparent_inputs > 0 || transparent_outputs > 0 {
        unknown.push(format!(
            "transparent bundle present ({transparent_inputs} inputs, {transparent_outputs} outputs) — \
             this signer only reviews shielded transactions"
        ));
    }
    if sapling_spends > 0 || sapling_outputs > 0 {
        unknown.push(format!(
            "sapling bundle present ({sapling_spends} spends, {sapling_outputs} outputs) — \
             this signer only reviews shielded transactions"
        ));
    }

    // Spends: redacted values make the fee unverifiable.
    for s in &collected_spends {
        if s.value_zat.is_none() {
            unknown.push(format!(
                "{} action {}: spend value redacted — fee cannot be computed",
                s.pool, s.action_index
            ));
        }
        if !s.ours && s.value_zat.unwrap_or(0) > 0 {
            unknown.push(format!(
                "{} action {}: spend is not authorized by this vault (foreign key)",
                s.pool, s.action_index
            ));
        }
    }

    // Outputs.
    let mut outputs = Vec::with_capacity(collected_outputs.len());
    for o in &collected_outputs {
        let Some(recipient) = o.recipient else {
            unknown.push(format!(
                "{} action {}: recipient redacted",
                o.pool, o.action_index
            ));
            continue;
        };
        let Some(value_zat) = o.value_zat else {
            unknown.push(format!(
                "{} action {}: output value redacted",
                o.pool, o.action_index
            ));
            continue;
        };
        if o.note_recovered {
            if o.recovered_recipient != Some(recipient) || o.recovered_value != Some(value_zat) {
                unknown.push(format!(
                    "{} action {}: recovered note does not match the PCZT recipient/value",
                    o.pool, o.action_index
                ));
            }
        } else if value_zat > 0 {
            unknown.push(format!(
                "{} action {}: note encrypted under an unknown outgoing viewing key — \
                 memo cannot be displayed",
                o.pool, o.action_index
            ));
        }
        outputs.push(TxOutput {
            pool: o.pool.to_string(),
            action_index: o.action_index,
            recipient,
            value_zat,
            memo: o.memo.map(|m| m.to_vec()).unwrap_or_default(),
            memo_known: o.memo.is_some(),
            is_change: vault_address == Some(recipient) || internal_address == Some(recipient),
            user_address: o.user_address.clone(),
        });
    }

    // Fee from inspected values only.
    let mut fee: Option<u64> = None;
    if collected_spends.iter().all(|s| s.value_zat.is_some())
        && collected_outputs.iter().all(|o| o.value_zat.is_some())
    {
        let in_sum: i128 = collected_spends
            .iter()
            .map(|s| i128::from(s.value_zat.unwrap_or(0)))
            .sum();
        let out_sum: i128 = collected_outputs
            .iter()
            .map(|o| i128::from(o.value_zat.unwrap_or(0)))
            .sum();
        if in_sum >= out_sum {
            fee = Some(u64::try_from(in_sum - out_sum).unwrap_or(u64::MAX));
        } else {
            unknown.push("outputs exceed inputs — negative fee".to_string());
        }
    }
    let fee_zat = match fee {
        Some(f) => f,
        None => {
            unknown.push("fee could not be computed from the PCZT".to_string());
            // Keep a value so the record is still constructible; signing is
            // refused because `unknown` is non-empty.
            0
        }
    };

    // One FROST session signs one randomizer. A multi-note payment is signable in
    // a single session when every spend of ours carries the same alpha: the
    // aggregated signature then verifies under the same `rk` for each action.
    // Only disagreeing randomizers make the request unsignable here.
    let single_alpha = {
        let mut alphas = collected_spends
            .iter()
            .filter(|s| s.ours)
            .filter_map(|s| s.alpha);
        match alphas.next() {
            Some(first) if alphas.all(|a| a == first) => Some(first),
            _ => None,
        }
    };

    let spends = collected_spends
        .into_iter()
        .map(|s| TxSpend {
            pool: s.pool.to_string(),
            action_index: s.action_index,
            alpha: s.alpha,
            rk: s.rk,
            nullifier: s.nullifier,
            value_zat: s.value_zat,
            ours: s.ours,
        })
        .collect();

    let intent = TransactionIntent {
        vault_ak: ak,
        coin_type,
        consensus_branch_id,
        tx_version,
        sighash,
        outputs,
        fee_zat,
        unknown_outputs: unknown,
    };

    Ok(PcztReview {
        intent,
        spends,
        single_alpha,
    })
}

/// Validate a signing request against the PCZT it claims to be about.
///
/// A signer must never accept `message`/`alpha` from the coordinator: both are
/// re-derived from the PCZT and the request is refused unless they agree.
///
/// Refuses when the PCZT has no spend authorised by `ak`, when any output is
/// unverifiable, when `expected_sighash_hex` is not the PCZT's shielded sighash,
/// or when `expected_alpha_hex` is not the randomizer shared by this vault's
/// spends (a multi-note payment is accepted when all own spends share one alpha).
pub fn check_signing_request(
    pczt_bytes: &[u8],
    ak: [u8; 32],
    expected_sighash_hex: &str,
    expected_alpha_hex: &str,
) -> Result<PcztReview, FfiError> {
    let review = inspect_pczt(pczt_bytes, ak, None)?;
    if !review.intent.is_signable() {
        return Err(FfiError::Approval(format!(
            "refusing to sign: {}",
            review.intent.unknown_outputs.join("; ")
        )));
    }
    let expected_sighash = decode32(expected_sighash_hex, "message")?;
    if review.intent.sighash != expected_sighash {
        return Err(FfiError::Approval(format!(
            "signing request message {} does not match the PCZT sighash {}",
            expected_sighash_hex.trim(),
            hex::encode(review.intent.sighash)
        )));
    }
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
    let expected_alpha = decode32(expected_alpha_hex, "alpha")?;
    if alpha != expected_alpha {
        return Err(FfiError::Approval(format!(
            "signing request alpha {} does not match the PCZT randomizer {}",
            expected_alpha_hex.trim(),
            hex::encode(alpha)
        )));
    }
    Ok(review)
}

fn decode32(hexstr: &str, what: &str) -> Result<[u8; 32], FfiError> {
    let raw = hex::decode(hexstr.trim()).map_err(|e| FfiError::Hex(format!("{what}: {e}")))?;
    raw.try_into()
        .map_err(|_| FfiError::Hex(format!("{what} must be 32 bytes")))
}

/// `rk − alpha·G` — the `ak` a PCZT spend would need. Used to *diagnose* a
/// foreign PCZT (never to derive a signing key); the signing path always goes
/// the other way, `rk == ak + alpha·G` from a key it already holds.
pub fn ak_from_spend(rk: &[u8; 32], alpha: &[u8; 32]) -> Result<[u8; 32], Error> {
    let rk_el = crate::curve::element_from_bytes(rk)?;
    let a = crate::curve::scalar_from_bytes(alpha)?;
    let neg = crate::curve::neg_scalar(&a);
    Ok(crate::curve::element_to_bytes(
        &(rk_el + crate::curve::g_mul(&neg)),
    ))
}

/// Render the intent as the human-readable summary the signer shows. Kept in
/// core so tests and the Android layer agree on the same text.
pub fn summary(intent: &TransactionIntent) -> String {
    let mut s = String::new();
    s.push_str(&format!(
        "network: {} (coin type {}, branch {}, tx v{})\n",
        network_label(intent.coin_type),
        intent.coin_type,
        branch_name(intent.consensus_branch_id),
        intent.tx_version
    ));
    s.push_str(&format!("fee: {} zatoshi\n", intent.fee_zat));
    for (i, o) in intent.outputs.iter().enumerate() {
        let memo = if o.memo_known {
            o.memo_text()
        } else {
            "<not decryptable>".to_string()
        };
        s.push_str(&format!(
            "output {i}: {} {} zatoshi{}{} memo={:?}\n",
            if o.is_change { "change to" } else { "to" },
            hex::encode(o.recipient),
            o.value_zat,
            if o.is_change { " (vault)" } else { "" },
            memo
        ));
    }
    for u in &intent.unknown_outputs {
        s.push_str(&format!("UNVERIFIED: {u}\n"));
    }
    s
}
