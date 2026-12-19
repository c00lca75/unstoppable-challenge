# Frost Wallet — Recovery Limitations

**Snapshot:** 2026-12-19 **22:15** (+05). The new auth-bound Keystore/`KeystorePolicy` work and
legacy-seal retirement landed earlier; recovery itself (reshare/social/inheritance) was **not**
implemented. Nothing here is a recovery feature that was tested end-to-end; it is an inventory
of what the code does and does not support.

> **Bottom line:** the only recovery path is an exported, passphrase-encrypted **participant
> backup per share**. There is no seed phrase, no social recovery, no reshare, no view-key
> recovery, and no way to replace a lost share without moving the funds with the remaining
> threshold.

---

## 1. The recovery model

A vault is a FROST group key `ak` whose secret exists only as `n` shares, threshold `t`
(2-of-3 by default). There is **no** single secret that reconstructs the wallet (by design).
Consequences:

| Loss | Result |
|---|---|
| 1 device (1 share), `n=3, t=2` | the other two can still sign; the vault lives |
| 2 devices (2 shares) | **funds are unreachable forever** (on-chain, but no one can sign) |
| 1 device holding 2 shares (the DEV-ONLY create option or imported shares) | the vault is gone with that device |
| The only backup of a share + its device | that share is gone; if it was the second needed share, funds are lost |
| Backup passphrase | that backup is unrecoverable; the share is gone |
| Keystore key (local) | the local share is unrecoverable; restore from a backup |
| Wallet DB | history is re-scannable in principle (see §4), but the current code may not scan far enough |
| Address/FVK only | view-only; cannot spend |

`showCreate` now defaults to **one** share (`MainActivity.kt:685-707`): `createVault` generates
three shares in-process (`runDkg`) and saves only the first; the other two are destroyed, so the
local vault can receive but never spend. The **DEV ONLY** option keeps two shares, reaching the
threshold; `deviceShareWarning` warns that the device can sign alone. The roster-bound DKG
(`dkgRunAuthenticatedBootstrap`) is the way to create a real distributed vault; it keeps one
share per device and a roster.

---

## 2. What a backup contains

`WalletStore.exportPackage` (`Store.kt:204-215`) writes JSON:

```
{ "v": 1,
  "account": { fvk, ua, addr, parts, threshold, birthday, server, account, imported,
               distributed, room },
  "participant": "<id>",
  "share": base64( share_export(share, passphrase) ) }
```

- The share field is Argon2id + XChaCha20-Poly1305 ciphertext (`wallet_api.rs:740-777`).
- The account part (FVK, address, server, room id) is **plaintext**. A backup thief learns the
  vault and its viewing key without the passphrase.
- The backup is **one share**, not the vault. Restoring one backup restores one signer.
- `exportShare` verifies the backup round-trips and that the restored share has the same group
  key as the local first share (`MainActivity.kt:1636-1657`) — a good check.
- `importPackage` does **not** check that the imported share's group key matches the imported
  account's `ak` (`Store.kt:218-232`). A mismatched or attacker-made pair imports silently;
  signing then fails at `apply_spend_signature`, but a consistently attacker-made vault is a
  social-engineering risk.

---

## 3. Keystore loss

If the Keystore key is invalidated (factory reset, some OS upgrades, key reset):

- `WalletStore.load()` now reads only the account and does **not** decrypt shares
  (`Store.kt:157-162`);
- `shareFor()` throws a clear "vault shares are locked / local key unavailable" error;
- `KeystorePolicy` classifies the failure and `authorizeSecrets`/`handleSealError` surface it
  (`SecretAccess.kt:38-110`; `MainActivity.kt:3269-3422`); shares are **not** deleted.

This fixes the previous silent "0 signers" behavior. Two residual issues:

1. **Legacy fallback:** after a migration the non-auth `wrap` copy is retained
   (`Store.kt:263-273`), and `handleSealError` may offer it (`MainActivity.kt:3384-3401`). The
   user can continue with a weaker seal, or be told to restore a backup if it is gone.
2. **Identity seed:** the Ed25519 device identity is a separate plaintext 0600 file
   (`identity.rs:216-249`). If it is lost/corrupted, the device cannot act in its roster slot;
   there is no identity-recovery/rotation flow. The FROST share is still recoverable from a
   backup, but joining a roster with a new identity requires a new invite/roster (not
   implemented in the app).

The user must restore each share from a backup; the app now says so instead of silently
degrading.

---

## 4. Restore behavior and the birthday problem

`wallet_import_vault` (`wallet_api.rs:201-288`) creates the view-only account with a birthday
computed from the **current server tip minus 20 blocks** (lines 229-261). It does **not**
accept the birthday stored in the backup. The Android code passes only the FVK and the server
(`MainActivity.kt:714-728`, `766-770`), and `doSync` overwrites the stored birthday with the
new one (`MainActivity.kt:2104-2107`).

Consequences:

- A restored vault is scanned only from ~20 blocks before the restore. Notes received earlier
  are not seen, so the dashboard may show a **0 balance for a funded vault**.
- The funds are on-chain and not lost, but the app has no "rescan from height" control, so the
  user cannot recover the history without external tooling.
- The `VaultAccount.birthday` field is persisted but effectively unused for scanning.
- If the backup is restored onto a device that already has the same vault, `walletImportVault`
  can create a **second account with the same UFVK** (no dedup check), and `wallet_status`
  sums balances across accounts (`wallet_api.rs:404-414`) — a doubled balance is possible.
  Whether the SDK deduplicates internally is not verified.

This is display/recovery correctness, not a signature flaw — but it makes "restore" unreliable,
which is exactly when users need it.

---

## 5. No reshare / no share rotation

There is no protocol to:

- replace a lost share while keeping the same group key and address (FROST key refresh /
  re-sharing);
- rotate shares after a suspected compromise;
- change the threshold (`t`) or the participant set;
- add or remove a participant.

The only way to "repair" a 2-of-3 that lost one device is to create a **new vault** (new DKG,
new address) and sweep the funds with the two remaining shares. That requires the two remaining
shares to be available and online for signing; the old address becomes empty after the sweep
and the old vault is abandoned. There is no UI for this beyond a normal send.

There is also no **room passphrase rotation** that changes the shares: the room passphrase only
derives the relay room; changing it does not change `ak`, the shares, or the address.

---

## 6. No social recovery, no guardians, no inheritance

- No guardians/shares held by third parties.
- No time-locked recovery transaction.
- No inheritance/beneficiary flow.
- No key escrow.
- No "recovery kit" beyond per-share backup files.

This is a deliberate non-custodial posture, but it must be stated plainly: losing `n-t+1`
shares is permanent loss. For a 2-of-3, losing two devices ends the vault. For a treasury use
case, 2-of-3 with both backups on the same desk is effectively 1-of-1.

---

## 7. Device migration

- Moving a vault to a new device requires exporting a share from the old device (or a backup)
  and importing it on the new one (`Store.kt:204-232`).
- There is no device-to-device transfer, no QR share transfer, and no automatic migration of
  the Keystore key (by design: it is non-exportable).
- The wallet DB is not migrated; the new device re-scans from the server tip (§4), so history
  may be incomplete.
- `importPackage` refuses a different vault if one already exists (`Store.kt:221-226`); the
  user must delete the current vault first, which destroys its local shares.

---

## 8. Deletion

`forgetAll` (`Store.kt:330-351`) deletes the account, shares, DB/WAL/SHM, **both** wrapped
secrets, the audit log, and the auth Keystore key. It still does **not** delete `invoices`
(amounts, memos, addresses), `relay`, `fiat_currency`, or the rate cache. "Delete wallet from
this device" is not a full wipe. External backups are untouched by design.

---

## 9. Minimum operational guidance (until the code improves)

1. Use `n >= 3`, `t = 2`; keep one share per **separate** device, never two.
2. Export a backup of every share to **separate** media, with a long random passphrase stored
   separately from the backup.
3. Test a restore on a spare device before funding the vault.
4. Treat two backups in one place as one share.
5. Never reuse the room passphrase across ceremonies; assume it is public if the room id is.
6. If a device is lost, sweep the funds to a new vault with the remaining threshold as soon as
   possible; do not wait for a reshare feature that does not exist.
7. Keep a written record of the threshold, participant slots, and where each backup is — losing
   that map is losing the vault.

---

## 10. Status summary

| Capability | Status |
|---|---|
| Per-share encrypted backup | implemented (`wallet_api.rs:740-824`) |
| Backup round-trip verification | implemented in the UI |
| Restore from backup | implemented, but re-scans only tip-20 (see §4) |
| Keystore-loss detection/message | **implemented** (`KeystorePolicy` + UI); legacy copy retired after a proven protected unlock |
| Device identity recovery/rotation | **not implemented** (plaintext 0600 seed; new invite needed) |
| Reshare / key refresh | **not implemented** |
| Threshold/participant change | **not implemented** |
| Social recovery / guardians | **not implemented** |
| Inheritance / escrow | **not implemented** |
| Device-to-device transfer | **not implemented** |
| Full data wipe | partial (`forgetAll` misses invoices/relay/rates) |
| Recovery tests | **none executed** (JVM tests exist; no instrumentation/restore test) |
