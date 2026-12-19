# Frost Wallet — Android Key Storage (final state)

**Snapshot:** 2026-12-19 **22:15** (+05). This replaces the 21:38 version.

**Artifact caveat:** no build was run; the checked-in `.so`/bindings/APK are stale
(20:24/20:19/20:25). The source below is the final state; the current APK cannot exercise the new
FFI and fails closed.

---

## 1. What is stored, and where

| Data | Location | Protection | Source |
|---|---|---|---|
| Account (FVK, UA, server, room, roles) | `files/wallet/account.json` | app sandbox only | `Store.kt` |
| Participant share `s_i` | `files/wallet/shares/<id>.bin` | Argon2id + XChaCha20-Poly1305 | `Store.kt:187-200` |
| Wrap secret (auth) | prefs `wrap2` | AES-256-GCM under an **auth-bound** Keystore key (API 30+) | `Store.kt:210-246`; `AuthSealer.kt` |
| Wrap secret (legacy) | prefs `wrap` | AES-256-GCM under a **non-auth** Keystore key; **retired** after a proven protected unlock | `Store.kt:228-239, 263-273`; `MainActivity.kt:4000-4027` |
| Wallet DB (notes/history/memos) | `files/wallet/wallet.db` | **none** | `Store.kt` |
| Device identity seed (Ed25519) | `files/wallet/device_identity.json` | **plaintext hex, 0600** | `identity.rs:180-249` |
| Roster | `files/wallet/rooms/<room>/roster.json` | plaintext JSON, atomic write | `roster.rs:400-430` |
| Inspected PCZT | `files/wallet/rooms/<room>/requests/<id>.json` | plaintext JSON; erased on commit/reject, swept after 24 h | `request_guard.rs:240-315` |
| Audit log | `files/wallet/audit.log` | plaintext hash chain | `AuditLog.kt` |
| Pending tx / invoice / signing log / status | SharedPreferences | none | `MainActivity` |
| Exported backup | user file (SAF) | Argon2id + XChaCha20-Poly1305 | `Store.kt` |

`allowBackup="false"`; `USE_BIOMETRIC` permission; the demo APK remains **debug** (no
`FLAG_SECURE`, `run-as` reachable).

---

## 2. The auth-bound key and the legacy seal

### 2.1 Auth mode (API 30+)

`AuthSealer.ensureKey` (`AuthSealer.kt:46-76`):

- AES-256-GCM, `setUserAuthenticationRequired(true)`,
  `setUserAuthenticationParameters(0, AUTH_BIOMETRIC_STRONG or AUTH_DEVICE_CREDENTIAL)`,
  `setInvalidatedByBiometricEnrollment(false)`, random IV;
- `BiometricGate` shows `BiometricPrompt` with a `CryptoObject` (`BiometricGate.kt`);
- `authorizeSecrets` unwraps the wrap secret only after a successful prompt
  (`MainActivity.kt:3805-3836`).

Not requested/verified: StrongBox (`setIsStrongBoxBacked`), `KeyInfo`/attestation,
`setUnlockedDeviceRequired`.

### 2.2 Legacy mode (API 24–29, and migrated vaults)

`KeystoreSealer` (`Store.kt`) is non-auth AES-256-GCM; the app-level `BiometricGate` prompt is
the only gate. On API 30+ an existing legacy vault is offered a one-time re-seal after a
successful auth (`offerReseal`).

### 2.3 Retirement of the legacy copy

`retireLegacySealAfterProvenUnlock` (`MainActivity.kt:4000-4027`) runs on every successful
AUTH-mode unlock:

1. it decrypts one local share via the auth-bound key (proof the new key actually works);
2. on success it deletes the legacy `wrap` (`Store.removeLegacySealBestEffort`, `228-233`) and
   records `legacy_seal_removed`.

Consequences:

- **Before** the first proven protected unlock, the legacy non-auth copy still exists and can be
  used by code with app-sandbox access (root/debug/modified APK) without biometrics.
- **After** a successful retirement, the only local wrap secret is the auth-bound one; on API
  30+ the OS enforces the user-auth requirement for it.
- On API 24–29 there is no OS-enforced key; the prompt is app-level.
- `handleSealError` may offer the legacy copy if the auth key fails **before** retirement. The
  UI's `sealHonestyLine` (`MainActivity.kt:4038-4060`) states this explicitly.

**Therefore "OS-enforced" is true only after (a) API 30+, and (b) the legacy copy has been
retired.** Any general claim must carry both conditions.

---

## 3. Load/unlock, shares, backups

- `WalletStore.load()` reads only the account JSON; it does not decrypt shares. `shareFor(id)`
  decrypts on demand and requires an unlocked wrap secret.
- Signing/export/roster adoption call `authorizeSecrets` first; `lockSecrets()` drops the wrap
  secret after the operation.
- `KeystorePolicy` (`SecretAccess.kt`) classifies invalidation/lockout/no-enrollment/missing key
  and never deletes shares; `handleSealError` offers retry, legacy (if present), or restore.
- Backups: Argon2id (19 MiB, t=2, p=1) + XChaCha20-Poly1305, magic AAD; the UI enforces `>= 8`
  characters + repeat + advisory meter; `share_export` itself accepts any string.
- `importPackage` validates the participant id (`requireSafeId`), decrypts before writing, and
  refuses a different vault if one exists; it still does **not** check that the imported share's
  group key matches the account `ak`, and `saveShare` overwrites the slot file.
- `saveShare` uses `File.writeText` (non-atomic); a crash can truncate a share.
- `forgetAll` removes the account, shares, DB, both seals, audit log and the auth key; it still
  leaves `invoices`, `relay`, `fiat_currency` and the rate cache.

---

## 4. Invalidation / migration / recovery

| Event | Effect |
|---|---|
| Factory reset / key reset | Keystore key gone; `KeystorePolicy` reports; shares remain as files |
| Auth key invalid | retry, legacy copy if still present, else restore backup |
| Legacy copy retired | no fallback; restore a backup |
| New vault on API 30+ | auth key + prompt; the DKG result stays in memory if the user cancels |
| API 24–29 | legacy seal + app-level prompt |
| Delete wallet | partial wipe (see above) |

The identity seed has no Keystore wrapping and no recovery/rotation flow; losing it means the
device cannot act in its roster slot without a new identity/roster.

---

## 5. OS vs app (final)

| Guarantee | Provided by | Status |
|---|---|---|
| Key non-exportability | Android Keystore | yes (hardware not verified) |
| Per-use user auth | Keystore (API 30+) | yes **after legacy retirement** |
| OS gate on API 24–29 | — | **no** (app-level prompt) |
| App sandbox | Android | yes; debug `run-as` weakens it |
| No cloud/ADB backup | `allowBackup=false` | yes |
| StrongBox/attestation | — | **no** |
| Share blob | Argon2id + XChaCha20 + Keystore | yes |
| Identity seed | 0600 file | **no Keystore** |
| PCZT at rest | request store | plaintext until commit/reject/24 h |
| Wallet DB | none | **no** |
| Atomic share writes | — | **no** |
| Full wipe | partial | invoices/relay/rates remain |
| Screen capture | `FLAG_SECURE` | release only |
| Secrets in logs | signing log prefixes only | yes; Diagnostics shows the FVK on screen |

---

## 6. Recommendations

1. Keep the retirement unconditional and observable; never re-create the legacy copy.
2. Wrap the identity seed with the auth-bound key (or a separate one).
3. Encrypt or shorten the PCZT retention window; set explicit file permissions; delete on
   commit/reject (already done) and on app start (`sweep` currently runs on peek).
4. Encrypt the wallet DB.
5. Atomic share writes.
6. Bind imported shares to the account `ak`; derive the slot from `share.identifier()`.
7. StrongBox when available + `KeyInfo`; `setUnlockedDeviceRequired`.
8. `FLAG_SECURE` in all builds; full wipe including invoices/relay/rates.
9. Do not imply OS enforcement on API 24–29 or before retirement.
10. Execute the JVM tests and add instrumentation for auth success/cancel/lockout/invalidation,
    retirement, and wipe.

---

## 7. Status summary

| Item | Status |
|---|---|
| Auth-bound key + biometric prompt | implemented (API 30+) |
| Legacy seal retirement after proven unlock | implemented |
| Legacy seal fallback before retirement | present (documented) |
| API 24–29 OS gate | **absent** (app-level) |
| Identity seed protection | **plaintext 0600** |
| PCZT at rest | plaintext until commit/reject/24 h |
| Wallet DB encryption | **absent** |
| Atomic share writes | **absent** |
| Share↔account binding on import | **absent** |
| Full wipe | partial |
| StrongBox/attestation | **absent** |
| Built APK with the new flow | **not built** |
| Tests executed | **none** |
