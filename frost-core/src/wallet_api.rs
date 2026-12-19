//! Route F wallet layer: real testnet lightwalletd sync, view-only shared-vault
//! account, real PCZT proposal/creation, broadcast, and passphrase-encrypted
//! share backups.
//!
//! Safety rules:
//! - the wallet database holds only the **viewing** key (UFVK). Spending is
//!   authorized exclusively by FROST shares, never by a spending key in the DB;
//! - share backups are encrypted with Argon2id + XChaCha20-Poly1305 and never
//!   leave the process in plaintext;
//! - no secret (share, nonce, seed) is ever returned as a plain record string;
//! - the network layer is a stock `lightwalletd` gRPC client — no custom
//!   consensus or Orchard validation is reimplemented here.

use std::str::FromStr;
use std::sync::{Arc, Mutex};

use rand10::rand_core::UnwrapErr;
use rand10::rngs::SysRng;
use zcash_client_backend::data_api::chain::{error as chain_error, BlockCache, BlockSource};
use zcash_client_backend::data_api::scanning::ScanRange;
use zcash_client_backend::data_api::wallet::input_selection::{
    GreedyInputSelector, InputSelector, SpendPolicy,
};
use zcash_client_backend::data_api::wallet::{
    create_pczt_from_proposal, propose_transfer, ConfirmationsPolicy,
};
use zcash_client_backend::data_api::{
    Account, AccountBirthday, AccountPurpose, WalletRead, WalletWrite,
};
use zcash_client_backend::fees::zip317::SingleOutputChangeStrategy;
use zcash_client_backend::fees::{ChangeStrategy, DustOutputPolicy, StandardFeeRule};
use zcash_client_backend::proto::compact_formats::CompactBlock;
use zcash_client_backend::proto::service::compact_tx_streamer_client::CompactTxStreamerClient;
use zcash_client_backend::proto::service::{BlockId, ChainSpec, Empty, RawTransaction};
use zcash_client_backend::sync;
use zcash_client_backend::util::SystemClock;
use zcash_client_backend::wallet::OvkPolicy;
use zcash_client_backend::zip321::{Payment, TransactionRequest};
use zcash_client_sqlite::wallet::init::init_wallet_db;
use zcash_client_sqlite::WalletDb;
use zcash_keys::address::Address;
use zcash_keys::keys::{UnifiedAddressRequest, UnifiedFullViewingKey};
use zcash_primitives::transaction::builder::BundlePadding;
use zcash_protocol::consensus::{BlockHeight, Network, Parameters};
use zcash_protocol::memo::MemoBytes;
use zcash_protocol::value::Zatoshis;

use crate::uniffi_api::{FfiError, Share, SpendView};

type Rng = UnwrapErr<SysRng>;
type Db = WalletDb<rusqlite::Connection, Network, SystemClock, Rng>;
type Selector = GreedyInputSelector<Db>;
type Change = SingleOutputChangeStrategy<StandardFeeRule, Db>;

const NETWORK: Network = Network::TestNetwork;
const SERVER: &str = "https://testnet.zec.rocks:443";

fn open(path: &str) -> Result<Db, FfiError> {
    let mut db = Db::for_path(path, NETWORK, SystemClock, UnwrapErr(SysRng))
        .map_err(|e| FfiError::Wallet(e.to_string()))?;
    init_wallet_db(&mut db, None).map_err(|e| FfiError::Wallet(format!("{e}")))?;
    Ok(db)
}

fn runtime() -> Result<tokio::runtime::Runtime, FfiError> {
    tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .map_err(|e| FfiError::Network(e.to_string()))
}

async fn connect(
    url: &str,
) -> Result<CompactTxStreamerClient<tonic::transport::Channel>, FfiError> {
    // rustls 0.23 needs an explicit process-level provider; the librustzcash
    // workspace disables default features, so install `ring` once here.
    static PROVIDER: std::sync::Once = std::sync::Once::new();
    PROVIDER.call_once(|| {
        let _ = rustls::crypto::ring::default_provider().install_default();
    });
    let channel = tonic::transport::Channel::from_shared(url.to_string())
        .map_err(|e| FfiError::Network(e.to_string()))?
        .tls_config(
            tonic::transport::ClientTlsConfig::new().with_webpki_roots(),
        )
        .map_err(|e| FfiError::Network(e.to_string()))?
        .connect()
        .await
        .map_err(|e| FfiError::Network(e.to_string()))?;
    Ok(CompactTxStreamerClient::new(channel))
}

// ---------- records ----------

#[derive(uniffi::Record, Clone)]
pub struct VaultAccount {
    pub account_id: String,
    pub fvk_hex: String,
    pub unified_address: String,
    pub orchard_address_hex: String,
    pub birthday_height: u32,
    pub network: String,
}

#[derive(uniffi::Record, Clone)]
pub struct SyncStatus {
    pub chain_tip: u32,
    pub scanned: u32,
    /// Total balance, zatoshis (1 ZEC = 100_000_000 zat).
    pub balance_zat: u64,
    pub spendable_zat: u64,
    pub pending_zat: u64,
    pub synced: bool,
}

#[derive(uniffi::Record, Clone)]
pub struct TxRow {
    pub txid_hex: String,
    pub height: i64,
    /// Signed balance delta for this account (received minus spent), zatoshis.
    pub delta_zat: i64,
    pub fee_zat: Option<u64>,
}

#[derive(uniffi::Record, Clone)]
pub struct ServerInfo {
    pub chain_name: String,
    pub version: String,
    pub block_height: u64,
    pub sapling_activation_height: u64,
}

#[derive(uniffi::Record, Clone)]
pub struct PcztProposal {
    pub pczt: Vec<u8>,
    pub sighash_hex: String,
    pub spends: Vec<SpendView>,
    pub fee_zat: u64,
}

// ---------- server / network ----------

/// Query a `lightwalletd` server (real gRPC + TLS). Used by Settings/health.
#[uniffi::export]
pub fn wallet_server_info(server_url: String) -> Result<ServerInfo, FfiError> {
    let rt = runtime()?;
    rt.block_on(async {
        let mut client = connect(&server_url).await?;
        let info = client
            .get_lightd_info(Empty {})
            .await
            .map_err(|e| FfiError::Network(e.to_string()))?
            .into_inner();
        Ok(ServerInfo {
            chain_name: info.chain_name,
            version: info.version,
            block_height: info.block_height,
            sapling_activation_height: info.sapling_activation_height,
        })
    })
}

/// Derive the Orchard-only unified address from a 96-byte Orchard FVK.
#[uniffi::export]
pub fn fvk_to_unified_address(fvk_hex: String) -> Result<String, FfiError> {
    let bytes = hex::decode(&fvk_hex).map_err(|e| FfiError::Hex(e.to_string()))?;
    let fvk = orchard::keys::FullViewingKey::from_bytes(
        &bytes
            .as_slice()
            .try_into()
            .map_err(|_| FfiError::Setup("FVK must be 96 bytes".into()))?,
    )
    .ok_or_else(|| FfiError::Setup("invalid Orchard FVK".into()))?;
    let ufvk = UnifiedFullViewingKey::from_orchard_fvk(fvk)
        .map_err(|e| FfiError::Setup(format!("UFVK: {e:?}")))?;
    let (ua, _idx) = ufvk
        .default_address(UnifiedAddressRequest::ORCHARD)
        .map_err(|e| FfiError::Setup(format!("address: {e:?}")))?;
    Ok(ua.encode(&NETWORK))
}

/// Validate a Zcash address for testnet.
#[uniffi::export]
pub fn validate_address(address: String) -> bool {
    Address::decode(&NETWORK, &address).is_some()
}

// ---------- account ----------

/// Create an empty wallet database (idempotent; migrations run here).
#[uniffi::export]
pub fn wallet_create_db(path: String) -> Result<(), FfiError> {
    let _db = open(&path)?;
    Ok(())
}

/// Import the shared vault's Orchard FVK as a **view-only** account. The
/// birthday is the server's current tree state (a freshly created vault has no
/// earlier history); this is a real `GetTreeState` call.
#[uniffi::export]
pub fn wallet_import_vault(
    path: String,
    fvk_hex: String,
    account_name: String,
    server_url: String,
) -> Result<VaultAccount, FfiError> {
    let fvk_bytes = hex::decode(&fvk_hex).map_err(|e| FfiError::Hex(e.to_string()))?;
    let orchard_fvk = orchard::keys::FullViewingKey::from_bytes(
        &fvk_bytes
            .as_slice()
            .try_into()
            .map_err(|_| FfiError::Setup("FVK must be 96 bytes".into()))?,
    )
    .ok_or_else(|| FfiError::Setup("invalid Orchard FVK".into()))?;
    let ufvk = UnifiedFullViewingKey::from_orchard_fvk(orchard_fvk.clone())
        .map_err(|e| FfiError::Setup(format!("UFVK: {e:?}")))?;

    let (ua, _idx) = ufvk
        .default_address(UnifiedAddressRequest::ORCHARD)
        .map_err(|e| FfiError::Setup(format!("address: {e:?}")))?;
    let ua_str = ua.encode(&NETWORK);
    let orchard_address_hex = hex::encode(
        orchard_fvk
            .address_at(0u32, orchard::keys::Scope::External)
            .to_raw_address_bytes(),
    );

    let rt = runtime()?;
    let (birthday, height) = rt.block_on(async {
        let mut client = connect(&server_url).await?;
        let tip = client
            .get_latest_block(ChainSpec {})
            .await
            .map_err(|e| FfiError::Network(e.to_string()))?
            .into_inner();
        // Start 20 blocks before the tip: a brand-new vault has no earlier
        // funds, and this gives the wallet the confirmations it needs to build
        // an anchor immediately (ZIP-315 defaults: 3 trusted confirmations).
        let start = tip.height.saturating_sub(20);
        let ts = match client
            .get_tree_state(BlockId {
                height: start,
                hash: Vec::new(),
            })
            .await
        {
            Ok(r) => r.into_inner(),
            Err(_) => client
                .get_tree_state(BlockId {
                    height: tip.height,
                    hash: tip.hash,
                })
                .await
                .map_err(|e| FfiError::Network(e.to_string()))?
                .into_inner(),
        };
        let h = ts.height;
        let birthday = AccountBirthday::from_treestate(ts, None)
            .map_err(|e| FfiError::Wallet(format!("birthday: {e}")))?;
        Ok::<_, FfiError>((birthday, h))
    })?;

    let mut db = open(&path)?;
    db.import_account_ufvk(
        &account_name,
        &ufvk,
        &birthday,
        AccountPurpose::ViewOnly,
        None,
    )
    .map_err(|e| FfiError::Wallet(format!("{e}")))?;
    let account_ids = db
        .get_account_ids()
        .map_err(|e| FfiError::Wallet(format!("{e}")))?;
    let account_id = account_ids
        .last()
        .map(|id| format!("{id:?}"))
        .unwrap_or_default();

    Ok(VaultAccount {
        account_id,
        fvk_hex,
        unified_address: ua_str,
        orchard_address_hex,
        birthday_height: u32::try_from(height).unwrap_or(0),
        network: "test".into(),
    })
}

// ---------- sync ----------

#[derive(Default)]
struct MemBlockCache {
    blocks: Mutex<Vec<CompactBlock>>,
}

impl BlockSource for MemBlockCache {
    type Error = std::io::Error;

    fn with_blocks<F, WalletErrT>(
        &self,
        from_height: Option<BlockHeight>,
        limit: Option<usize>,
        mut with_block: F,
    ) -> Result<(), chain_error::Error<WalletErrT, Self::Error>>
    where
        F: FnMut(CompactBlock) -> Result<(), chain_error::Error<WalletErrT, Self::Error>>,
    {
        let start = from_height.map(u64::from).unwrap_or(0);
        let guard = self
            .blocks
            .lock()
            .map_err(|_| chain_error::Error::BlockSource(std::io::Error::other("cache poisoned")))?;
        let mut n = 0usize;
        for b in guard.iter() {
            if b.height >= start {
                with_block(b.clone())?;
                n += 1;
                if limit.is_some_and(|l| n >= l) {
                    break;
                }
            }
        }
        Ok(())
    }
}

#[async_trait::async_trait]
impl BlockCache for MemBlockCache {
    fn get_tip_height(&self, range: Option<&ScanRange>) -> Result<Option<BlockHeight>, Self::Error> {
        let guard = self
            .blocks
            .lock()
            .map_err(|_| std::io::Error::other("cache poisoned"))?;
        let mut best: Option<u64> = None;
        for b in guard.iter() {
            let h = b.height;
            let in_range = range
                .map(|r| r.block_range().contains(&BlockHeight::from_u32(u32::try_from(h).unwrap_or(0))))
                .unwrap_or(true);
            if in_range && best.map(|x| h > x).unwrap_or(true) {
                best = Some(h);
            }
        }
        Ok(best.map(|h| BlockHeight::from_u32(u32::try_from(h).unwrap_or(0))))
    }

    async fn read(&self, range: &ScanRange) -> Result<Vec<CompactBlock>, Self::Error> {
        let guard = self
            .blocks
            .lock()
            .map_err(|_| std::io::Error::other("cache poisoned"))?;
        Ok(guard
            .iter()
            .filter(|b| {
                range
                    .block_range()
                    .contains(&BlockHeight::from_u32(u32::try_from(b.height).unwrap_or(0)))
            })
            .cloned()
            .collect())
    }

    async fn insert(&self, mut compact_blocks: Vec<CompactBlock>) -> Result<(), Self::Error> {
        let mut guard = self
            .blocks
            .lock()
            .map_err(|_| std::io::Error::other("cache poisoned"))?;
        guard.append(&mut compact_blocks);
        Ok(())
    }

    async fn delete(&self, range: ScanRange) -> Result<(), Self::Error> {
        let mut guard = self
            .blocks
            .lock()
            .map_err(|_| std::io::Error::other("cache poisoned"))?;
        guard.retain(|b| {
            !range
                .block_range()
                .contains(&BlockHeight::from_u32(u32::try_from(b.height).unwrap_or(0)))
        });
        Ok(())
    }
}

fn status_from_db(db: &Db) -> Result<SyncStatus, FfiError> {
    let snapshot = db
        .get_wallet_snapshot(ConfirmationsPolicy::default())
        .map_err(|e| FfiError::Wallet(format!("{e}")))?;
    match snapshot {
        None => Ok(SyncStatus {
            chain_tip: 0,
            scanned: 0,
            balance_zat: 0,
            spendable_zat: 0,
            pending_zat: 0,
            synced: false,
        }),
        Some(s) => {
            let mut total = 0u64;
            let mut spendable = 0u64;
            let mut pending = 0u64;
            for (_id, bal) in s.account_balances().iter() {
                total = total.saturating_add(u64::from(bal.total()));
                spendable = spendable
                    .saturating_add(u64::from(bal.orchard_balance().spendable_value()))
                    .saturating_add(u64::from(bal.ironwood_balance().spendable_value()));
                pending = pending
                    .saturating_add(u64::from(bal.orchard_balance().value_pending_spendability()))
                    .saturating_add(u64::from(bal.orchard_balance().change_pending_confirmation()))
                    .saturating_add(u64::from(bal.ironwood_balance().value_pending_spendability()))
                    .saturating_add(u64::from(bal.ironwood_balance().change_pending_confirmation()));
            }
            let tip = u32::from(s.chain_tip_height());
            let scanned = u32::from(s.fully_scanned_height());
            Ok(SyncStatus {
                chain_tip: tip,
                scanned,
                balance_zat: total,
                spendable_zat: spendable,
                pending_zat: pending,
                synced: tip > 0 && scanned >= tip,
            })
        }
    }
}

/// Sync the account with a real `lightwalletd` server. Downloads compact blocks,
/// trial-decrypts them against the vault UFVK, and commits note data to the DB.
#[uniffi::export]
pub fn wallet_sync(path: String, server_url: String) -> Result<SyncStatus, FfiError> {
    let rt = runtime()?;
    let mut db = open(&path)?;
    let cache = MemBlockCache::default();
    rt.block_on(async {
        let mut client = connect(&server_url).await?;
        let run = tokio::time::timeout(
            std::time::Duration::from_secs(180),
            sync::run(&mut client, &NETWORK, &cache, &mut db, 1000),
        )
        .await
        .map_err(|_| FfiError::Network("sync timed out after 180s".into()))?;
        run.map_err(|e| FfiError::Network(format!("{e}")))?;
        Ok::<(), FfiError>(())
    })?;
    status_from_db(&db)
}

/// Balance/height snapshot without touching the network.
#[uniffi::export]
pub fn wallet_status(path: String) -> Result<SyncStatus, FfiError> {
    let db = open(&path)?;
    status_from_db(&db)
}

/// Transaction history read from the wallet DB (`v_transactions`).
#[uniffi::export]
pub fn wallet_history(path: String) -> Result<Vec<TxRow>, FfiError> {
    let db = open(&path)?;
    // Ensure the schema exists before querying the view.
    drop(db);
    let conn = rusqlite::Connection::open_with_flags(
        &path,
        rusqlite::OpenFlags::SQLITE_OPEN_READ_ONLY,
    )
    .map_err(|e| FfiError::Wallet(e.to_string()))?;
    let mut stmt = conn
        .prepare(
            "SELECT txid, mined_height, account_balance_delta, fee_paid \
             FROM v_transactions ORDER BY mined_height DESC, txid",
        )
        .map_err(|e| FfiError::Wallet(e.to_string()))?;
    let rows = stmt
        .query_map([], |row| {
            let txid: Vec<u8> = row.get(0)?;
            let height: Option<i64> = row.get(1)?;
            let delta: Option<i64> = row.get(2)?;
            let fee: Option<i64> = row.get(3)?;
            Ok(TxRow {
                txid_hex: hex::encode(txid),
                height: height.unwrap_or(-1),
                delta_zat: delta.unwrap_or(0),
                fee_zat: fee.and_then(|f| u64::try_from(f).ok()),
            })
        })
        .map_err(|e| FfiError::Wallet(e.to_string()))?;
    let mut out = Vec::new();
    for r in rows {
        out.push(r.map_err(|e| FfiError::Wallet(e.to_string()))?);
    }
    Ok(out)
}

// ---------- send: proposal -> PCZT ----------

/// Build a real Orchard PCZT for `to_address`/`amount_zat` from the synced notes.
/// Fails honestly (insufficient funds / sync required) when there is nothing to
/// spend; it never fabricates inputs.
#[uniffi::export]
pub fn wallet_propose_pczt(
    path: String,
    to_address: String,
    amount_zat: u64,
    memo: Option<String>,
) -> Result<PcztProposal, FfiError> {
    let recipient = Address::decode(&NETWORK, &to_address)
        .ok_or_else(|| FfiError::Wallet("invalid testnet address".into()))?;
    let amount = Zatoshis::from_u64(amount_zat).map_err(|e| FfiError::Wallet(format!("{e}")))?;

    let mut db = open(&path)?;
    let account_id = *db
        .get_account_ids()
        .map_err(|e| FfiError::Wallet(format!("{e}")))?
        .first()
        .ok_or_else(|| FfiError::Wallet("no account in wallet".into()))?;

    // The group spend key `ak` is the first 32 bytes of the account FVK. PCZTs
    // can carry dummy actions with foreign `rk`; only spends whose
    // `rk == ak + alpha*G` may be signed by this vault.
    let ak: [u8; 32] = {
        let account = db
            .get_account(account_id)
            .map_err(|e| FfiError::Wallet(format!("{e}")))?
            .ok_or_else(|| FfiError::Wallet("account not found".into()))?;
        let ufvk = account
            .ufvk()
            .ok_or_else(|| FfiError::Wallet("account has no UFVK".into()))?;
        let orchard_fvk = ufvk
            .orchard()
            .ok_or_else(|| FfiError::Wallet("account has no Orchard FVK".into()))?;
        let bytes = orchard_fvk.to_bytes();
        let mut ak = [0u8; 32];
        ak.copy_from_slice(&bytes[..32]);
        ak
    };

    let payment = match memo.as_deref().map(str::trim).filter(|m| !m.is_empty()) {
        Some(text) => {
            let memo_bytes = MemoBytes::from_bytes(text.as_bytes())
                .map_err(|e| FfiError::Wallet(format!("memo: {e}")))?;
            Payment::new(
                recipient.to_zcash_address(&NETWORK),
                Some(amount),
                Some(memo_bytes),
                None,
                None,
                vec![],
            )
            .map_err(|e| FfiError::Wallet(format!("{e}")))?
        }
        None => Payment::without_memo(recipient.to_zcash_address(&NETWORK), amount),
    };
    let request = TransactionRequest::new(vec![payment])
        .map_err(|e| FfiError::Wallet(format!("{e}")))?;

    let selector: Selector = GreedyInputSelector::new();
    let change: Change = SingleOutputChangeStrategy::new(
        StandardFeeRule::Zip317,
        None,
        zcash_protocol::ShieldedPool::Orchard,
        DustOutputPolicy::default(),
    );

    let proposal = propose_transfer::<_, _, _, _, zcash_client_sqlite::wallet::commitment_tree::Error>(
        &mut db,
        &NETWORK,
        account_id,
        &selector,
        &change,
        request,
        ConfirmationsPolicy::default(),
        &SpendPolicy::default(),
        None,
        None,
    )
    .map_err(|e| FfiError::Wallet(format!("{e}")))?;

    let fee = u64::from(proposal.steps()[0].balance().fee_required());

    let mut rng = UnwrapErr(SysRng);
    let pczt = create_pczt_from_proposal::<
        Db,
        Network,
        <Selector as InputSelector>::Error,
        <Change as ChangeStrategy>::FeeRule,
        <Change as ChangeStrategy>::Error,
        _,
    >(
        &mut db,
        &NETWORK,
        &SystemClock,
        &mut rng,
        account_id,
        OvkPolicy::Sender,
        &proposal,
        None,
        BundlePadding::DEFAULT,
    )
    .map_err(|e| FfiError::Wallet(format!("{e}")))?;

    let bytes = pczt
        .serialize()
        .map_err(|e| FfiError::Wallet(format!("serialize: {e:?}")))?;
    let parsed = crate::pczt::parse_orchard_spends_extract_only(&bytes)?;
    let sighash_hex = hex::encode(parsed.sighash);
    let mut spends = Vec::new();
    for s in parsed.spends {
        if crate::pczt::verify_rk(ak, s.alpha, &s.rk).is_ok() {
            spends.push(SpendView {
                pool: s.pool.to_string(),
                action_index: s.action_index,
                alpha_hex: hex::encode(s.alpha),
                rk_hex: hex::encode(s.rk),
                nullifier_hex: hex::encode(s.nullifier),
                value: s.value,
            });
        }
    }
    if spends.is_empty() {
        return Err(FfiError::Wallet(
            "PCZT has no spend authorized by this vault".into(),
        ));
    }

    Ok(PcztProposal {
        pczt: bytes,
        sighash_hex,
        spends,
        fee_zat: fee,
    })
}

#[derive(Debug)]
enum ApplyErr {
    Parse(pczt::roles::low_level_signer::OrchardParseError),
    Apply(orchard::pczt::SignerError),
    NoAction(u32),
}
impl From<pczt::roles::low_level_signer::OrchardParseError> for ApplyErr {
    fn from(e: pczt::roles::low_level_signer::OrchardParseError) -> Self {
        ApplyErr::Parse(e)
    }
}
impl From<orchard::pczt::SignerError> for ApplyErr {
    fn from(e: orchard::pczt::SignerError) -> Self {
        ApplyErr::Apply(e)
    }
}

/// Apply one aggregated FROST signature to one Orchard action of the PCZT.
/// The PCZT signer re-verifies the signature against the spend's `rk` before
/// accepting it; a wrong signature is rejected here.
#[uniffi::export]
pub fn apply_spend_signature(
    pczt_bytes: Vec<u8>,
    sighash_hex: String,
    action_index: u32,
    signature_hex: String,
    pool: String,
) -> Result<Vec<u8>, FfiError> {
    let pczt = pczt::Pczt::parse(&pczt_bytes).map_err(|e| FfiError::Pczt(e.to_string()))?;
    let sighash: [u8; 32] = hex::decode(&sighash_hex)
        .map_err(|e| FfiError::Hex(e.to_string()))?
        .try_into()
        .map_err(|_| FfiError::Hex("sighash must be 32 bytes".into()))?;
    let sig_bytes: [u8; 64] = hex::decode(&signature_hex)
        .map_err(|e| FfiError::Hex(e.to_string()))?
        .try_into()
        .map_err(|_| FfiError::Hex("signature must be 64 bytes".into()))?;

    use pczt::roles::low_level_signer::Signer as LowLevelSigner;
    let apply = |bundle: &mut orchard::pczt::Bundle| -> Result<(), ApplyErr> {
        let actions = bundle.actions_mut();
        let action = actions
            .get_mut(action_index as usize)
            .ok_or(ApplyErr::NoAction(action_index))?;
        let sig = orchard::primitives::redpallas::Signature::<
            orchard::primitives::redpallas::SpendAuth,
        >::from(sig_bytes);
        action.apply_signature(sighash, sig)?;
        Ok(())
    };
    let signer = LowLevelSigner::new(pczt);
    let signed = if pool == "ironwood" {
        signer.sign_ironwood_with::<ApplyErr, _>(|_p, bundle, _m| apply(bundle))
    } else {
        signer.sign_orchard_with::<ApplyErr, _>(|_p, bundle, _m| apply(bundle))
    }
    .map_err(|e| FfiError::Pczt(format!("{e:?}")))?;
    signed
        .finish()
        .serialize()
        .map_err(|e| FfiError::Pczt(format!("{e:?}")))
}

/// Broadcast a fully proved and extracted transaction. The caller must have
/// shown the user an explicit confirmation first.
#[uniffi::export]
pub fn wallet_broadcast(tx_bytes: Vec<u8>, server_url: String) -> Result<String, FfiError> {
    let rt = runtime()?;
    rt.block_on(async {
        let mut client = connect(&server_url).await?;
        let resp = client
            .send_transaction(RawTransaction {
                data: tx_bytes,
                ..Default::default()
            })
            .await
            .map_err(|e| FfiError::Network(e.to_string()))?
            .into_inner();
        if resp.error_code != 0 {
            return Err(FfiError::Network(format!(
                "lightwalletd rejected the transaction: {} ({})",
                resp.error_message, resp.error_code
            )));
        }
        Ok("accepted".to_string())
    })
}

// ---------- encrypted share backup ----------

const SHARE_MAGIC: &[u8] = b"ZKFSHARE1";

fn derive_key(passphrase: &str, salt: &[u8; 16]) -> Result<[u8; 32], FfiError> {
    use argon2::{Algorithm, Argon2, Params, Version};
    let params = Params::new(19_456, 2, 1, Some(32)).map_err(|e| FfiError::Setup(e.to_string()))?;
    let argon = Argon2::new(Algorithm::Argon2id, Version::V0x13, params);
    let mut key = [0u8; 32];
    argon
        .hash_password_into(passphrase.as_bytes(), salt, &mut key)
        .map_err(|e| FfiError::Setup(e.to_string()))?;
    Ok(key)
}

/// Encrypt a participant share for backup/transfer.
/// Format: magic(9) ‖ salt(16) ‖ nonce(24) ‖ ciphertext.
#[uniffi::export]
pub fn share_export(share: Arc<Share>, passphrase: String) -> Result<Vec<u8>, FfiError> {
    use chacha20poly1305::aead::{Aead, KeyInit, Payload};
    use chacha20poly1305::{XChaCha20Poly1305, XNonce};

    let parts = share.export_parts()?;
    let mut plain = Vec::with_capacity(parts.0.len() + parts.1.len() + 8);
    plain.extend_from_slice(&(parts.0.len() as u32).to_le_bytes());
    plain.extend_from_slice(&parts.0);
    plain.extend_from_slice(&(parts.1.len() as u32).to_le_bytes());
    plain.extend_from_slice(&parts.1);

    let mut salt = [0u8; 16];
    let mut nonce = [0u8; 24];
    use rand::RngCore as _;
    let mut rng = rand::thread_rng();
    rng.fill_bytes(&mut salt);
    rng.fill_bytes(&mut nonce);

    let key = derive_key(&passphrase, &salt)?;
    let cipher = XChaCha20Poly1305::new((&key).into());
    let ct = cipher
        .encrypt(
            XNonce::from_slice(&nonce),
            Payload {
                msg: &plain,
                aad: SHARE_MAGIC,
            },
        )
        .map_err(|_| FfiError::Setup("encryption failed".into()))?;
    zeroize::Zeroize::zeroize(&mut plain);

    let mut out = Vec::with_capacity(SHARE_MAGIC.len() + 16 + 24 + ct.len());
    out.extend_from_slice(SHARE_MAGIC);
    out.extend_from_slice(&salt);
    out.extend_from_slice(&nonce);
    out.extend_from_slice(&ct);
    Ok(out)
}

/// Decrypt a share backup. Wrong passphrase or tampering fails authentication.
#[uniffi::export]
pub fn share_import(bytes: Vec<u8>, passphrase: String) -> Result<Arc<Share>, FfiError> {
    use chacha20poly1305::aead::{Aead, KeyInit, Payload};
    use chacha20poly1305::{XChaCha20Poly1305, XNonce};

    let min = SHARE_MAGIC.len() + 16 + 24 + 16;
    if bytes.len() < min || &bytes[..SHARE_MAGIC.len()] != SHARE_MAGIC {
        return Err(FfiError::Setup("not a ZKF share backup".into()));
    }
    let salt: [u8; 16] = bytes[SHARE_MAGIC.len()..SHARE_MAGIC.len() + 16]
        .try_into()
        .expect("length checked");
    let nonce = &bytes[SHARE_MAGIC.len() + 16..SHARE_MAGIC.len() + 40];
    let ct = &bytes[SHARE_MAGIC.len() + 40..];

    let key = derive_key(&passphrase, &salt)?;
    let cipher = XChaCha20Poly1305::new((&key).into());
    let mut plain = cipher
        .decrypt(
            XNonce::from_slice(nonce),
            Payload {
                msg: ct,
                aad: SHARE_MAGIC,
            },
        )
        .map_err(|_| FfiError::Setup("wrong passphrase or corrupted backup".into()))?;

    if plain.len() < 8 {
        return Err(FfiError::Setup("corrupt backup".into()));
    }
    let kp_len = u32::from_le_bytes(plain[..4].try_into().unwrap()) as usize;
    if plain.len() < 4 + kp_len + 4 {
        return Err(FfiError::Setup("corrupt backup".into()));
    }
    let kp = plain[4..4 + kp_len].to_vec();
    let rest = &plain[4 + kp_len..];
    let pub_len = u32::from_le_bytes(rest[..4].try_into().unwrap()) as usize;
    if rest.len() < 4 + pub_len {
        return Err(FfiError::Setup("corrupt backup".into()));
    }
    let public = rest[4..4 + pub_len].to_vec();
    zeroize::Zeroize::zeroize(&mut plain);

    Share::import_parts(&kp, &public)
}

/// Parse a Zcash address string (exposed for the UI's live validation).
#[uniffi::export]
pub fn address_kind(address: String) -> Result<String, FfiError> {
    let a = Address::decode(&NETWORK, &address)
        .ok_or_else(|| FfiError::Setup("invalid address".into()))?;
    Ok(match a {
        Address::Unified(_) => "unified".into(),
        Address::Sapling(_) => "sapling".into(),
        Address::Transparent(_) => "transparent".into(),
        Address::Tex(_) => "transparent".into(),
    })
}

/// Parse a decimal ZEC amount ("0.0001") into zatoshis.
#[uniffi::export]
pub fn parse_zec(amount: String) -> Result<u64, FfiError> {
    let v = f64::from_str(amount.trim()).map_err(|e| FfiError::Hex(e.to_string()))?;
    if !v.is_finite() || v < 0.0 {
        return Err(FfiError::Hex("invalid amount".into()));
    }
    let zat = (v * 100_000_000.0).round();
    if zat > 21_000_000.0 * 100_000_000.0 {
        return Err(FfiError::Hex("amount too large".into()));
    }
    Ok(zat as u64)
}

// Keep the default server visible to the UI without hardcoding it there.
#[uniffi::export]
pub fn default_server() -> String {
    SERVER.to_string()
}
