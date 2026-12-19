# FROST Integration into Unstoppable Wallet — Technical Research

**Date:** 2026-12-18 (research snapshot)
**Author:** AI research (Senior Cryptography / Zcash protocol / Android wallet analysis)
**Scope:** Native Orchard FROST wallet inside Unstoppable Android; initial configuration 2-of-3.
**Status:** Research only — no source code modified, no commits, no dependencies changed.

---

## 1. Executive Summary

**GO — technically feasible, with a clear architecture and proven prior art.**

Native Orchard FROST (2-of-3) integration into Unstoppable Android is feasible **without modifying the cryptographic internals of the Zcash SDK**, because:

1. **The SDK already exposes an external-signer PCZT pipeline.** `createPcztFromProposal` → `redactPcztForSigner` → (external FROST signing) → `addProofsToPczt` → `createTransactionFromPczt(pcztWithProofs, pcztWithSignatures)` finalizes and broadcasts. The spend-authorization signature is the *only* component FROST replaces.
2. **ZIP-312 + the Orchard builder make proof generation viewing-key-only.** `orchard::builder::Builder::add_spend(fvk, note, path)` needs only the FullViewingKey; `ask` is required only for the spend-authorization signature, which FROST replaces. No full spending key needs to exist on any device. **VERIFIED** (zec-multisig source, orchard usage).
3. **Complete prior art already ran on mainnet.** `zec-multisig` (MIT OR Apache-2.0) is an 11,582-line Rust crate that performs DKG, custodian protocols, note selection, Orchard spend assembly, sighash, and FROST aggregation over the audited `reddsa` ciphersuite — and **produced a real Ironwood 2-of-3 spend on mainnet on 2026-09-21** (tx `e4e66e727475429093147e60f5924fd1111ac4276aa9dee3dea844cd0eda87e6`). **VERIFIED** (README, source).
4. **Unstoppable already supports Zcash view-only accounts** (`AccountType.ZcashViewingKey`, UFVK import) and the SDK is a pinned NU8-compatible fork (`c611f90700`).

The work is therefore not "can FROST work?" (proven) but **"how much of the FROST core to reuse (zec-multisig) vs. rebuild, and how to bridge Rust → Android (UniFFI/JNI) + surface a shared-vault account in WalletKit."**

**Main technical blockers** (ranked): (1) PCZT-format interop between the SDK's `createPcztFromProposal` output and a FROST signing core that must recompute the sighash and verify each spend before signing; (2) whether `addProofsToPczt` can prove with a view-only (UFVK-only) account — if not, proofs must be generated in the Rust core (orchard `ProvingKey`); (3) mobile nonce/custody hygiene for FROST Round 1 and ZIP-312's Coordinator-privacy trust model.

---

## 2. Existing Unstoppable Architecture

### 2.1 Module layout (VERIFIED — `unchallenge` clone, branch `main` @ `d590be0f`, fork of upstream `develop`)

```
app/                       thin shell (MainApp, MainActivity, flavors)
walletkit/                 all logic; depends on designkit, components, subscriptions-*, dapp-core
walletkit-chain-<chain>/   one module per blockchain, same package root as walletkit
walletkit-chain-zcash/     Zcash module (49 .kt files)
architecture-tests/        Konsist rules
```

Dependencies point one way: `app → walletkit → designkit/components`, `walletkit-chain-* → walletkit`; chain modules never import from `app` (enforced by Konsist in `architecture-tests`). Source: `AGENTS.md` "Project Structure".

### 2.2 Account model (VERIFIED)

`walletkit/src/main/java/io/horizontalsystems/walletkit/entities/Account.kt`
- `Account` (line 21), `sealed class AccountType` (line 119) with variants: `Mnemonic` (line 222, words+passphrase), `ZcashViewingKey` (line 196: `ufvk` + `birthdayHeight`), plus EvmAddress/Solana/Tron/Ton/Stellar/Xrp/Near/Thorchain/Mayachain/Bitcoin/MoneroWatch.
- **Reuse for FROST:** a new `AccountType.SharedVault(...)` (group UFVK + local FROST share metadata) fits the sealed hierarchy; Zcash ViewKey precedent shows view-only accounts are a first-class citizen.

### 2.3 Key management (VERIFIED at WalletKit level, PARTIALLY VERIFIED for storage details)

- WalletKit `AccountType.Mnemonic` holds seed words; `ZcashAdapter` reads `wallet.account.type` seed (`ZcashAdapter.kt:123-124`).
- Zcash SDK account creation: `AccountCreateSetup(... seed ...)`; view-only wallets open with `WalletInitMode.ExistingWallet` when `seed == null` (`ZcashAdapter.kt:262-267`).
- Storage layer (seed encryption, OS KeyStore) lives in `app`/WalletKit core managers — not re-audited in depth here (**PARTIALLY VERIFIED**). A FROST share must be stored with equivalent protection; this is new work.

### 2.4 Zcash integration module (`walletkit-chain-zcash`) (VERIFIED)

Key file: `walletkit-chain-zcash/src/main/java/io/horizontalsystems/walletkit/core/adapters/zcash/ZcashAdapter.kt`
- Sync/balance: `synchronizer.latestHeight` (`:403`), `receivedPayments()` = `transactionsProvider.all()` filtered incoming (`:397`).
- Addresses: `getUnifiedAddress` (`:289`), `getCustomUnifiedAddress(UnifiedAddressRequest.Orchard)` (`:428`), shielded variant (`:447`).
- Send path (current, usk-based): `createProposal(request)` → `synchronizer.proposeFulfillingPaymentUri(zcashAccount, canonicalUri())` (`:604-610`), then `sendProposal(proposal)` → internal `send()` → `synchronizer.broadcaster.submit(transaction, endpoint)` (`:585-625`). **This path signs inside the SDK with the unified spending key — not FROST-usable as-is** (see §7).

---

## 3. Current Zcash Integration

### 3.1 SDK dependency — a Zodl fork (VERIFIED)

`gradle/libs.versions.toml`:
```
86:  zcashSdk = "c611f90700"
264:  zcash-android-sdk        = com.github.horizontalsystems.zodl-android-wallet-sdk:zcash-android-sdk @ c611f90700 (JitPack)
267:  zcash-android-backend    = ...:zcash-android-backend @ c611f90700
269:  zcash-android-slipstream = ...:zcash-android-sdk-slipstream @ c611f90700
272:  zcash-android-lightwallet-client = ...:lightwallet-client @ c611f90700
```
Comment at `:260-262`: a Horizontal Systems build of the **Zodl** Zcash SDK, pinned so it knows NU8 (ZIP 280). `walletkit-chain-zcash/build.gradle.kts:34-37` wires the four artifacts.
- **Implication:** FROST work must target this fork's API surface. The pinned commit `c611f90700` was not resolvable from the shallow clone (tip audited: `53723999`, 2026-09-09); API surface verified at tip. **PARTIALLY VERIFIED** that tip == pinned surface; treat `c611f90700` as authoritative for builds.

### 3.2 SDK capability surface — external-signer PCZT pipeline (VERIFIED, decisive)

`cash.z.ecc.android.sdk.Synchronizer` (`sdk-lib/src/main/java/cash/z/ecc/android/sdk/Synchronizer.kt`):
- `proposeFulfillingPaymentUri(...)` (`:435`)
- `createProposedTransactions(proposal, usk)` (`:479`) — *internal-signing path*
- **`createPcztFromProposal(accountUuid, proposal): Pczt`** (`:503`) — build an unsigned, unproved partial tx (PCZT)
- **`redactPcztForSigner(pczt): Pczt`** (`:518`) — strip to Signer-role data
- `pcztRequiresSaplingProofs(pczt)` (`:529`)
- **`addProofsToPczt(pczt): Pczt`** (`:537`) — add ZK proofs
- **`createTransactionFromPczt(pcztWithProofs, pcztWithSignatures)`** (`:552`) — finalize a PCZT that was *separately proven and signed*, store, submit.
- `Pczt` model: `cash/z/ecc/android/sdk/model/Pczt.kt` (opaque `ByteArray`, `toByteArray()`, no internals leaked).
- **No FROST / threshold / multisig code anywhere in the SDK** (grep across `sdk-lib` → only voting models + tx encoder/broadcast internals). **VERIFIED.**

This is precisely the "Prover/Signature" role split used by ZF `zcash-sign` and by `predgeAI/zcash-escrow` (see §7): the SDK can build and prove, an **external party supplies the spend-authorization signatures**, and the SDK finalizes and broadcasts.

---

## 4. FROST Implementation Comparison

| Implementation | Orchard RedPallas | Re-Randomized (ZIP-312) | DKG | Trusted Dealer | Coordinator / Participant | Reusable library | Android (FFI) | Audit |
|---|---|---|---|---|---|---|---|---|
| `ZcashFoundation/frost` @ `0966bd1` (2026-07-21) | ❌ (ciphersuite-generic: ed25519/ed448/p256/ristretto255/secp256k1/`frost-rerandomized`) | ✅ `frost-rerandomized` crate | ✅ `frost-core::keys::dkg` (RFC 9591) | ✅ (RFC 9591 keygen) | ✅ (via frost-tools demos) | ✅ crates.io | — | ✅ NCC Group 2021 (`zcash-frost-audit-report-20210323.pdf` in repo) + Least Authority |
| `ZcashFoundation/reddsa` @ `4ab3f7f` (2026-11-13) | ✅ **RedPallas + RedJubjub** (ZIP-312 reference impl) | ✅ randomized exposed | ✅ via frost-core dkg re-export (verify) | ✅ | — (library) | ✅ `reddsa`, `features=["frost"]` | — | ✅ (reddsa/frost lineage; see audit pdf) |
| `ZcashFoundation/frost-tools` @ `53df99c` (2026-10-14) | ✅ via reddsa | ✅ | ✅ `dkg` demo | ✅ `trusted-dealer` demo | ✅ `coordinator`, `participant`, `server`, `frost-client` | ✅ CLI + `zcash-sign` (PCZT external signer) | — | ✅ frostd (Least Authority) |
| `zyn-io/zec-multisig` @ `9609bae` (2026-09-22) | ✅ RedPallas via `reddsa 0.5` | ✅ `frost-rerandomized 3` | ✅ `ceremony`/`dkg_net` over x25519+ChaCha20-Poly1305 | ❌ (no dealer) | ✅ `custodian`/`custody_net` (daemon protocol) | ✅ crate `zec-multisig` | — (would need UniFFI) | ⚠️ crypto layer audited; **assembly NOT independently audited** |

Evidence:
- frost layout (repo top-level crates incl. `frost-rerandomized`); no redpallas inside frost — RedPallas lives in reddsa. **VERIFIED**
- `frost-rerandomized/README.md`: ciphersuite-generic; "the Zcash ciphersuites in reddsa do expose the randomized functionality." **VERIFIED**
- `reddsa/README.md` §FROST + `Cargo.toml:64` ("Expose some internal functions useful for e.g. FROST"). **VERIFIED**
- `frost-tools/README.md`: projects = trusted-dealer, dkg, coordinator, participant, server, frost-client, zcash-sign; "RedPallas ciphersuite compatible with Zcash". **VERIFIED**
- `zec-multisig/README.md` + `Cargo.toml` (`reddsa = { version = "0.5", features = ["frost"] }`, `frost-rerandomized = "3"`), mainnet tx statement. **VERIFIED**

**Licensing:** all of frost/reddsa/frost-tools/zec-multisig are MIT and/or Apache-2.0 dual. Compatible with Unstoppable (MIT). **VERIFIED** (LICENCE/LICENSE files, Cargo.toml `license`).

---

## 5. ZIP-312 Technical Analysis (VERIFIED — full spec read)

Status: **Draft**, category Wallet. "FROST for Spend Authorization Multisignatures."

- **Adapts FROST (RFC 9591) to Zcash spend authorization** with *re-randomization* for unlinkability; signatures verify as normal Sapling (RedJubjub) / Orchard (RedPallas) spend authorization.
- **Key split is `ask` only.** "the spend authorization private key ask is the particular key that must be used." The ZK proof is NOT split: "the proof generation will still be performed by a single participant, likely the one that created the transaction." **The Coordinator therefore creates the proof.**
- **Randomizer in Round 2:** `randomizer_generate()` derives `randomizer = HR(rng_randomizer ‖ encode_signing_package(msg, commitment_list))`; the Coordinator sends it to signers over a **confidential and authenticated** channel along with message + commitments. Randomized signing: `sk_i += randomizer`, `group_public_key += randomizer·G`.
- **SIGHASH check is outside the ZIP:** "more data is needed to be sent ... possibly the transaction itself, openings of value commitments, decryption of note ciphertexts ... and the signers MUST check that the given SIGHASH matches ... or compute the SIGHASH themselves." → Each signer needs the full PCZT (this is what `redactPcztForSigner` should leave intact: outputs, commitments, ciphertexts, memo, fee).
- **Threat model:** Coordinator trusted with privacy (can break unlinkability) but **cannot forge without MIN_PARTICIPANTS**; key share holders trusted with privacy. **Non-requirements:** no coordinator removal, no linkability prevention for holders, key generation out of scope, network privacy out of scope.
- **Key generation note:** ask derived via DKG (not from `sk`) means **no seed-phrase recovery of the group key** — the shares ARE the backup.
- **Ciphersuites:** `FROST(Pallas, BLAKE2b-512)` (Orchard/RedPallas) with HR = BLAKE2b-512("FROST_RedPallasA", m); Jubjub/RedJubjub for Sapling. Reference implementation: **reddsa crate**.
- **"Only distributes spend authorization" is correct:** the Orchard Spend proof is generated with the FullViewingKey; spend authorization = RedPallas signature on the sighash, which FROST replaces.

---

## 6. Proposed Architecture

### 6.1 Roles

```
Participant A (buyer)    Participant B (seller)      Participant C (arbiter/backup)
  FROST share s_A           FROST share s_B             FROST share s_C
  shared FVK (view)         shared FVK (view)            shared FVK (view)
        │                        │                            │
        └────────── FROST DKG (reddsa dkg / zec-multisig ceremony,
                      x25519+ChaCha20-Poly1305 transport) ──┘
                          │ group key = ak_G  (ask never exists)
                          ▼
              Orchard UA derived from ak_G (+ nk, rivk shared)
                          │
              Unstoppable Wallet per participant:
                AccountType.SharedVault (group UFVK view + own share)
                          │
   ┌──────────────────────┼──────────────────────────┐
 Coordinator (any party, trusted with privacy)        │
   builds Proposal (SDK propose* → createPcztFromProposal)
   redactPcztForSigner → PCZT_R
   Broadcasts rounds to quorum of 2 signers (E2E PQ/Noise)
   Signer: compute sighash from PCZT, verify outputs/ciphertexts/memo/fee
           FROST Round 1 (fresh nonces), Round 2 (randomizer from Coordinator)
   Coordinator aggregates shares → RedPallas Signature per spend action
   apply_signature into PCZT (Rust core) → addProofsToPczt → createTransactionFromPczt → broadcast via SDK/lightwalletd
```

### 6.2 Where each operation happens

| Operation | Participant device | Coordinator | Unstoppable SDK | lightwalletd |
|---|---|---|---|---|
| DKG ceremony | ✅ generates own share, seals pieces (PQ-KEM or x25519+ChaCha) | ✅ (may be one of them) | — | — |
| Group ak / UA / UFVK derivation | ✅ local (reddsa/orchard) | ✅ | view (import UFVK) | — |
| Balance sync | — | — | ✅ `synchronizer` (UFVK/ivk scan) | ✅ compact blocks |
| Note selection / proposal build | — | ✅ (or via SDK) | ✅ `createPcztFromProposal` | ✅ chain data |
| Sighash + signer verification | ✅ each signer (from PCZT bytes) | ✅ checks | — | — |
| FROST R1/R2, aggregation | ✅ shares; aggregation at coordinator | ✅ | — | — |
| Proofs | — | ✅ `addProofsToPczt` (or Rust `ProvingKey`) | ✅ | — |
| Finalize + broadcast | — | ✅ | ✅ `createTransactionFromPczt` | ✅ submit |

### 6.3 Recommended integration shape

- **Rust core (new crate or fork of zec-multisig)** doing: DKG ceremony, FROST rounds, sighash computation from a PCZT byte buffer, per-action signer checks, signature application into PCZT. Exposed to Android via **UniFFI** (generates Kotlin bindings; used elsewhere in the Zcash ecosystem). **Component to build.**
- **SDK reuse (unchanged):** `createPcztFromProposal`, `redactPcztForSigner`, `addProofsToPczt`, `createTransactionFromPczt`. Requires the FROST account to be a **view-only (UFVK) account** — supported today (`AccountType.ZcashViewingKey`, `WalletInitMode.ExistingWallet`).
- **WalletKit change (small):** new `AccountType.SharedVault`, an adapter mode that routes send through the PCZT pipeline instead of `createProposedTransactions`/usk, plus a "vault signing screen" that runs FROST rounds with the other parties.

---

## 7. Source Code Integration Points (VERIFIED unless noted)

| Point | File:line | Role | Reuse for FROST |
|---|---|---|---|
| Proposal from URI | `ZcashAdapter.kt:604` `proposeFulfillingPaymentUri` | build payment proposal | ✅ (input to PCZT path) |
| Unsigned PCZT | SDK `Synchronizer.kt:503` `createPcztFromProposal` | **new**: hands bytes to FROST core | ✅ |
| Signer redaction | SDK `Synchronizer.kt:518` `redactPcztForSigner` | **new**: per-signer view | ✅ |
| Proving | SDK `Synchronizer.kt:537` `addProofsToPczt` | **new**: view-key-only proof (verify) | ⚠️ needs test with UFVK-only account |
| Finalize+broadcast | SDK `Synchronizer.kt:552` `createTransactionFromPczt` | **new**: takes signed+proved PCZT | ✅ |
| Internal signing (must be bypassed) | SDK `Synchronizer.kt:479` `createProposedTransactions` | usk-based; **not** FROST-usable | ❌ for vault accounts |
| Account type | `Account.kt:119,196` | add `SharedVault` | ✅ |
| Adapter wiring | `walletkit-chain-zcash` `ZcashAdapter.kt` | new vault-send branch | ✅ (new code) |
| Broadcast | `ZcashAdapter.kt:585-625` / `Synchronizer.broadcaster.submit` | reuse for finalize output | ✅ |

Rust/FFI: **no FROST exists in SDK or WalletKit** — the whole FROST side (DKG, rounds, aggregation, sighash/PCZT checks) is net-new (or re-used from zec-multisig via UniFFI). **VERIFIED.**

---

## 8. Key Compatibility Analysis (evidence-based)

1. **Can we create an Orchard wallet via FROST DKG without ever reconstructing the full spending key?** **YES.** DKG over `frost-core::keys::dkg` yields `ak`; proof generation needs only the FVK (`add_spend(fvk, note, path)` — zec-multisig `payout.rs:347`); ask never exists. **VERIFIED** (zec-multisig source; ZIP-312 §Key Generation).
2. **Can the public key derive a valid Orchard UA?** **YES** — build UA/Orchard receiver from `ak` + shared `nk`, `rivk` (orchard `UnifiedAddress` APIs; the SDK imports such UAs). **PARTIALLY VERIFIED** — the exact derivation utility must be written (orchard crate provides receivers; no SDK helper for FROST-ak specifically).
3. **Can Unstoppable display balance with a UFVK?** **YES** — `AccountType.ZcashViewingKey` + `WalletInitMode.ExistingWallet` (seed==null path) exist. **VERIFIED.**
4. **Can the SDK construct a tx for a FROST-controlled wallet?** **YES, via PCZT path** — `createPcztFromProposal` builds an unsigned PCZT from a proposal; note selection needs only viewing data. **VERIFIED** (API), **PARTIALLY VERIFIED** that the view-only account can run it (needs test).
5. **Replace normal RedPallas signing with FROST?** **YES** — the SDK leaves spend-authorization to the PCZT Signer role; `createTransactionFromPczt(pcztWithSignatures)` accepts externally signed PCZTs. FROST produces byte-compatible RedPallas signatures (ZIP-312). **VERIFIED** (API contract; ZIP-312).
6. **Does the SDK expose the tx data and signing hooks?** **YES** — `createPcztFromProposal`, `redactPcztForSigner`, `createTransactionFromPczt`; `Pczt.toByteArray()`. Sighash computation + signer checks must be done in the Rust core (not in SDK). **VERIFIED.**
7. **Reuse the existing transaction builder without modifying crypto internals?** **YES** — the internal-signing path (`createProposedTransactions`) is bypassed; the builder/proposal/PCZT machinery is reused as-is. **PARTIALLY VERIFIED** — depends on `addProofsToPczt` working on a UFVK-only account.
8. **What changes in WalletKit?** New `AccountType.SharedVault`, vault send branch (PCZT pipeline + FROST round driver), FROST share storage, vault UI. **Verified scope** (no SDK internals touched).
9. **NU8-compatible integration?** The SDK is pinned to the NU8-capable Zodl fork (`c611f90700`); PCZT/Proposal APIs audited at fork tip. **VERIFIED** that the surface exists; **PARTIALLY VERIFIED** for the exact pinned commit.
10. **Impossible / custom-only parts:** DKG + FROST protocol itself, sighash-from-PCZT + signer verification, PCZT signature application, share backup/reshare, transport between participants. All custom (Rust), none inside the SDK.

---

## 9. Security and Threat Model

| Threat | Scenario | Mitigation | Status |
|---|---|---|---|
| Nonce reuse (FROST R1) | reused `(d,e)` leaks share | one-time nonces, per-signer storage 0600, delete-on-use; app sandbox; no cloud sync (same discipline as predgeAI/zescrow) | design |
| Malicious Coordinator | wrong SIGHASH/substituted tx | each signer recomputes sighash from PCZT and verifies outputs/ciphertexts/memo/fee before Round 1 (signer policy) | required (Rust core) |
| Rogue Coordinator forging | asks 1 signer to co-sign an attack | threshold ≥ 2; Coordinator can't sign alone | FROST property |
| Malicious participant | invalid share / wrong randomizer | `verify_signature_share` before aggregation; randomizer from Coordinator validated | FROST property |
| Participant auth / channel | MITM replaces round messages | E2E encrypted+authenticated transport (x25519+ChaCha20-Poly1305 — zec-multisig; or Noise, PQ optional per project rule) | design |
| Replay | re-sign same sighash/nonces | expiry height check; nonce deletion; tx substitution on finalize re-checked | design |
| Share backup / loss | lost share | repairable threshold (`reddsa::frost::redpallas::keys::repairable`, predgeAI verified); 2-of-3 ⇒ 2 survive | available |
| DKG abort | one party offline mid-ceremony | restart ceremony; no single point | design |
| Metadata leakage | tx timing, coordinator sees all | ZIP-312 acknowledges; Coordinator trusted with privacy; Tor for network (Unstoppable has Tor) | accepted per ZIP-312 |
| Device compromise | app sandbox, key exfiltration | Android Keystore/encrypted DB for share; passkey; DKG not possible on attacker | design |
| ZK proof honesty | proof created by Coordinator with FVK | proof is public-verifiable; Coordinator can't spend without quorum | protocol property |

**ZIP-312 note:** "The Coordinator is trusted with the privacy of the transaction" — for a 2-of-3 vault this means any signer could be the Coordinator and see the tx; privacy is not increased by FROST itself (only custody). **Explicitly disclosed.**

---

## 10. Licensing Analysis (VERIFIED)

- Unstoppable (Android): MIT.
- frost / frost-core / frost-rerandomized: MIT OR Apache-2.0 (dual).
- reddsa: MIT OR Apache-2.0 (dual).
- frost-tools: Apache-2.0 + MIT.
- zec-multisig: MIT OR Apache-2.0 (`Cargo.toml license`).
- zcash-android-sdk (Zodl fork): MIT lineage.
→ No license blocker for embedding in an MIT Unstoppable fork; attribute per dual-license terms. **VERIFIED.**

---

## 11. Competitor Analysis (VERIFIED against zechub wallet list + repos)

- **zec-multisig (zyn-io):** the only *library* that already does shielded FROST custody end-to-end and ran a mainnet Ironwood 2-of-3 spend. It is Rust + CLI daemons — **not a mobile wallet**. Integrating it (or its design) into a phone wallet is the genuinely new contribution.
- **YWallet:** audited briefly (index page); advanced wallet features (memo/QR/proposals), but **no evidence of FROST/DKG/shared Orchard wallets** on the inspected surface. **UNVERIFIED** beyond index page (deep source audit out of scope here).
- **predgeAI/zcash-escrow:** desktop/CLI FROST 2-of-3 escrow with PCZT signer policy; not a wallet product; used as signer-policy reference.
- **No shipped mobile wallet offers native Orchard FROST/DKG/shared wallets** per the ZecHub 44-wallet feature matrix (voting: only Vizor/Zodl; escrow/FROST: none). **VERIFIED.**
- **Genuinely new:** in-wallet shared Orchard vault (2-of-3) with DKG + on-chain Ironwood spends from an Android wallet, reusing the SDK's external-signer PCZT path.

---

## 12. MVP Implementation Plan (hackathon, Testnet, 2-of-3)

1. **FROST core (Rust)** — fork `zec-multisig` (already mainnet-proven) OR rebuild minimal: `reddsa` DKG + `frost-rerandomized` rounds + sighash-from-PCZT + signer checks + `apply_signature`. **2–3 days** for a competent Rust engineer; 1 day if forking zec-multisig.
2. **UniFFI bridge** → Kotlin bindings (`frost-bridge`). **0.5–1 day.**
3. **WalletKit:** `AccountType.SharedVault` + adapter mode using `createPcztFromProposal → redactPcztForSigner → [UniFFI FROST] → addProofsToPczt → createTransactionFromPczt`. **1.5–2 days.**
4. **UI:** vault setup (DKG invite), vault balance, "request approval" screen, broadcast status. **1 day.**
5. **Testnet walk:** 3 devices/emulators, 2 signers online, Ironwood Testnet tx. **0.5–1 day.**

**Total:** ~5–8 person-days for a working Testnet 2-of-3 demo; ~2–4 more for hardening/audit before real funds.

**Blockers to de-risk first:** (a) PCZT interop test (SDK `createPcztFromProposal` output ↔ Rust sighash); (b) `addProofsToPczt` on a UFVK-only account; (c) x86 emulator support — Zcash SDK ships ARM libs (phone/ARM emulator required).

---

## 13. Technical Blockers (ranked)

1. **PCZT wire-format interop.** The Rust core must parse the SDK's PCZT, compute the ZIP-244 sighash, verify each Orchard action (outputs, ciphertexts, memo, ZIP-317 fee), and write back signatures. Format drift across SDK versions is the highest integration risk. (predgeAI did this against ZF `zcash-sign`; here it's against the SDK fork's own PCZT — needs a conformance test.)
2. **Proof generation with UFVK-only account.** If `addProofsToPczt` internally requires the unified spending key, the FROST path must generate proofs in the Rust core (orchard `ProvingKey::build`, as zec-multisig does). Resolves to a test early in the MVP.
3. **Mobile FROST hygiene.** Nonce persistence/one-time use, share-at-rest encryption, and the ZIP-312 Coordinator-privacy trust disclosure on a phone UX; plus ARM-only native libs.

---

## 14. Final Recommendation

**GO — but as a shared-vault feature layered on the SDK's external-signer PCZT pipeline, reusing `zec-multisig`/`reddsa`/`frost-rerandomized` in Rust behind UniFFI.**

- Do **not** modify SDK crypto internals (not needed).
- Do **not** write a from-scratch FROST; fork/borrow zec-multisig's proven operational design.
- First milestone (before any UI): a **Testnet 2-of-3 Ironwood spend** proving the four-way interop (SDK proposal → PCZT → Rust FROST → SDK finalize). Nothing else matters until that runs.
- Be explicit to users/judges about ZIP-312's Coordinator-privacy trust model (privacy is not improved by FROST; custody is).

---

## Final Questions

**A. Is native Orchard FROST integration into Unstoppable technically feasible?**
YES. Proven end-to-end by zec-multisig (mainnet Ironwood 2-of-3, 2026-09-21) and by the SDK's external-signer PCZT pipeline. **VERIFIED.**

**B. Can we reuse the existing Zcash SDK?**
YES — `createPcztFromProposal`, `redactPcztForSigner`, `addProofsToPczt`, `createTransactionFromPczt` provide the full external-signer flow. FROST itself is absent and must come from Rust. **VERIFIED.**

**C. Can we reuse the existing transaction builder?**
YES — via the PCZT path. The proposal/builder/note-selection machinery is reused unchanged; only the internal usk signing path is bypassed for vault accounts. **PARTIALLY VERIFIED** (see blocker 2).

**D. Which components must be developed from scratch?**
Rust FROST core (DKG, rounds, aggregation, sighash-from-PCZT, signer verification, signature application) + UniFFI bindings + WalletKit `SharedVault` account type + vault UI + participant transport. None of the SDK's crypto internals.

**E. Fastest secure path to a working 2-of-3 Testnet demo?**
Fork zec-multisig (mainnet-proven) → UniFFI → Unstoppable vault-send branch over the PCZT pipeline → 3 testnet accounts/2 signers. **~5–8 person-days.**

**F. Three biggest technical risks?**
1. PCZT format interop (SDK ↔ Rust sighash/apply).
2. `addProofsToPczt` on a UFVK-only account (fallback: prove in Rust).
3. Mobile FROST nonce/share hygiene + ARM-only native libs on emulator workflows.

**G. Exact files/classes to modify?**
- New: Rust `frost-bridge` crate + UniFFI; `AccountType.SharedVault` in `walletkit/.../entities/Account.kt`; vault adapter branch in `walletkit-chain-zcash/.../ZcashAdapter.kt`; vault UI module.
- Changed: send routing (bypass `createProposedTransactions` for vault accounts); account serialization; (no SDK source changes).
- Reference: `Synchronizer.kt:503,518,537,552`; `Pczt.kt`; `Account.kt:119,196`.

**H. Native integration or separate FROST module?**
**Separate Rust module behind UniFFI** (like zec-multisig), consumed by WalletKit via a narrow interface. Native integration into the SDK would fork the Rust SDK core for no benefit and break the pinned NU8 build.

---

### Appendix — Evidence Index

| Claim | Evidence |
|---|---|
| SDK version pinned | `gradle/libs.versions.toml:86,260-272` |
| External-signer PCZT API | `Synchronizer.kt:503,518,529,537,552`; `Pczt.kt` |
| No FROST in SDK | grep `sdk-lib` (only voting/tx-encoder hits) |
| View-only accounts | `Account.kt:196` `ZcashViewingKey`; `ZcashAdapter.kt:262-267` |
| Send path (usk) | `ZcashAdapter.kt:585-625,604-610` |
| ZIP-312 | full spec read (Pallas ciphersuite, Round-2 randomizer, Coordinator threat model) |
| FROST stacks | `frost@0966bd1`, `reddsa@4ab3f7f`, `frost-tools@53df99c`, `zec-multisig@9609bae` |
| zec-multisig mainnet spend | README tx `e4e66e72…` (2026-09-21) |
| Proof = FVK only | `zec-multisig/src/payout.rs:347` `add_spend(fvk,…)`, `:44-49,532,639-660` |
| Fork state | `unchallenge main@d590be0f` (rebase on upstream `develop@7427c069`) |
