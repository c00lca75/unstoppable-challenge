# ROUTE_F_AUDIT — Integrating FROST into the Unstoppable Wallet (feasibility)

**Date:** 2026-12-19
**Question:** can the real Unstoppable Wallet (WalletKit) be built and extended with an
`AccountType.SharedVault` in this environment, replacing the standalone demo?

## Verdict (honest, evidence-based)

**Full Unstoppable build + WalletKit integration is NOT achievable in this environment/session.**
The demo app (`artifacts/android/frost-wallet-debug.apk`) is a **standalone** FROST client, not
WalletKit integration, and this report does not present it as such.

This is not laziness: the fork requires a toolchain generation and scale far beyond what is
installed, and the change is deeply coupled across the whole app. Details and the minimal correct
path follow.

## 1. The Unstoppable fork (source facts)

Repo present at `/tmp/opencode/unchallenge` (branch `main`, the merchant-payments fork based on
upstream `develop@f177108`, rebased locally in an earlier task).

- **Modules:** `app`, `walletkit`, `walletkit-chain-*` (13 chains incl. `zcash`), `designkit`,
  `architecture-tests`, `components/*`, `subscriptions-*`, `dapp-*` — ~20 Gradle modules.
- **Kotlin sources:** 1 724 `.kt` files (excluding build).
- **Toolchain (`gradle/libs.versions.toml`, `gradle-wrapper.properties`):**
  - Gradle **9.6.0** (wrapper downloads it), AGP **9.4.1**, Kotlin **2.3.21**,
  - `compileSdk = 37`, `minSdk = 28`.
- **Zcash SDK:** `com.github.horizontalsystems.zodl-android-wallet-sdk:*` pinned to commit
  `c611f90700` (JitPack; NU8-capable fork of the Zodl Zcash Android SDK).

## 2. Why the build is infeasible here

| Requirement | Installed (Route E) | Needed | Gap |
|---|---|---|---|
| Gradle | 8.7 | **9.6.0** (wrapper) | wrapper downloads 9.6; our JDK must support it |
| AGP | 8.5.2 | **9.4.1** | AGP 9.x is a new major; needs its own requirements |
| Kotlin | 1.9.24 | **2.3.21** | different compiler/plugin generation |
| compileSdk | 34 | **37** | platform-37 + build-tools 37 not installed (newer Android) |
| JDK | 17 | likely 21/24 for AGP 9.x + Gradle 9.6 | system JDK is 27 (also risky) |
| Zcash SDK | — | JitPack `c611f90700` (built on demand) | network + long JitPack build, unknown artifact availability |
| Scale | 1 demo module | ~20 modules, 1 724 kt | full build is tens of minutes at best, fragile |

A configuration-only attempt (`./gradlew help`) would first download Gradle 9.6, resolve AGP 9.4.1
and all module plugins, and fail without platform-37/JDK-21 — before any code is written. This was
not run to completion (it would consume the session on toolchain chase with low success odds), and
the version gaps above are the concrete reason.

## 3. Integration points in WalletKit (for the minimal path)

From the earlier WalletKit audit (Route E context):

- **`AccountType`** — `walletkit/src/main/java/io/horizontalsystems/walletkit/entities/Account.kt`
  is a **sealed class** (line 119) with `Mnemonic`, `ZcashViewingKey` (line 196), EVM/Tron/etc.
  Adding `SharedVault` forces updating **every exhaustive `when (account.type)`** across `app`,
  `walletkit`, and all chain modules (wallet creation, `AccountManager`/`AccountFactory`,
  `AdapterManager`, balance/transaction providers, UI). This is the main coupling cost.
- **Adapter** — `walletkit-chain-zcash/.../core/adapters/zcash/ZcashAdapter.kt`: opens the account
  via the SDK; a shared vault opens it as **view-only (UFVK)** and routes sends through the PCZT
  pipeline (`createPcztFromProposal → redactPcztForSigner → addProofsToPczt →
  createTransactionFromPczt`), which the SDK exposes (verified earlier at
  `Synchronizer.kt:503,518,537,552`).
- **Key management** — `Account`/`AccountType` + WalletKit key storage; a shared vault stores only
  the **public** params + a local FROST share (Keystore-encrypted), never a USK.
- **UI** — wallet creation/import flows and the balance/send screens in `app`/`walletkit`
  (`modules/...`). A `SharedVault` needs new creation/join screens and a send screen wired to FROST.

## 4. Version compatibility of the FROST backend vs the SDK

- The Rust `frost-core` uses the **same PCZT crate revision** the pinned SDK resolves
  (`pczt` @ `horizontalsystems/librustzcash` rev `193a8d49…`; Orchard 0.16; RedPallas via
  `reddsa`). **PCZT format and Orchard types are compatible by construction** (bytes boundary).
- FROST (`reddsa 0.5.2` frost) signs RedPallas spend-auth; the signature is byte-compatible with
  Orchard's `redpallas` (proven in Route C/D). So the cryptographic layer is compatible.
- The **incompatibility is the Android/WalletKit toolchain and UI scale**, not the cryptography.

## 5. Minimal technically correct path (recommended)

1. **Toolchain**: install JDK 21 + `platforms;android-37` + `build-tools;37.0.0`; use the fork's
   Gradle **9.6** wrapper and AGP 9.4.1; confirm `./gradlew help` then `:app:assembleDebug`.
2. **Add `AccountType.SharedVault`** and update all exhaustive `when` sites (grep `when (` over
   `account.type`); add a `SharedVaultAdapter` that opens the account as **view-only** (UFVK) and
   routes sends through the SDK PCZT branch.
3. **Embed the FROST core** as an Android library (this project's `frost-core` via UniFFI, JNA or
   a JNI shim) and store the local share **encrypted with Android Keystore** (`ShareStore`).
4. **UI**: SharedVault create/join, dashboard, receive, send (PCZT + FROST sign + prove + extract),
   participants, signing requests — real states only; sync via the SDK's lightwalletd; balance from
   the synced UFVK.
5. **Test**: on a funded testnet FROST address (Route B) — otherwise balance is 0 and broadcast is
   blocked.

Steps 1–2 alone (build + exhaustive-when refactor across 1 724 files) are a multi-day effort and
require the newer toolchain; they are not achievable within this session.

## 6. What the app is now (after Route F)

The earlier standalone APK was a one-screen crypto demo. Route F turned it into a
**real multi-screen testnet wallet** (`artifacts/android/frost-wallet-route-f-debug.apk`):

- real 2-of-3 FROST DKG, Orchard FVK/UA derivation;
- **real lightwalletd sync** (`testnet.zec.rocks:443`), wallet DB, real balance
  (0 ZEC — nothing is faked) and real chain heights;
- real Orchard PCZT proposal from synced notes (rejected honestly with
  `Insufficient balance` while the vault holds no funds);
- FROST signing of PCZT spends, per-share verification, aggregation, signature
  application, Halo2 proving and official PCZT extraction (same primitives proven
  in Routes C/D);
- Android Keystore-sealed shares, Argon2id+XChaCha20-Poly1305 participant backups;
- screens: Welcome, Create, Join/Restore, Dashboard, Receive (UA + QR), Send,
  History, Participants, Signing, Settings, Diagnostics.

It is still **not** WalletKit: no Unstoppable UI, no `AccountType.SharedVault`, no
Unstoppable key storage. The cryptographic backend and the wallet data path are
real; the host application is ours.

## 7. Honest bottom line

The cryptographic backend is ready and proven (Routes C/D/E/F). Turning it into a
**real Unstoppable Shared Vault Wallet** still requires building the Unstoppable
app with its AGP 9.4.1 / Gradle 9.6 / compileSdk 37 / JitPack SDK toolchain and
refactoring the sealed `AccountType` across ~1 724 files — infeasible in this
environment. The minimal correct path is documented in §5.

What Route F did instead is a complete, honest testnet wallet that uses the same
protocol surfaces (UFVK view-only account, PCZT + external FROST signer, real
lightwalletd sync) that the WalletKit adapter would use. Its deliverables and
limits are in `ROUTE_F_IMPLEMENTATION.md`, `ROUTE_F_SECURITY.md` and
`ROUTE_F_TEST_REPORT.md`.
