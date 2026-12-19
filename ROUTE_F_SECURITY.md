# ROUTE_F_SECURITY — Shared Vault Wallet

**Date:** 2026-12-19
**Scope:** the Route F Android app, its Rust wallet layer, local storage and the
FROST/PCZT signing flow. Route C/D cryptography is unchanged.

---

## 1. Assets and adversary

| Asset | Where it lives | Compromise impact |
|---|---|---|
| FROST signing share `s_i` | Rust `Share`, sealed blob on disk | with a second share: theft of vault funds |
| FROST nonces `(d, e)` | Rust `Signer` (memory only) | reuse leaks `s_i` |
| Orchard UFVK | wallet DB + account JSON | full view of the vault's history |
| Wrap secret | Android Keystore-sealed prefs | decrypts the local share blob |
| Backup passphrase | user memory / SAF file | decrypts an exported share |

Adversaries considered: another app on the device, physical access to an
unlocked/rooted device, a malicious/compromised `lightwalletd`, a malicious
cosigner, and a corrupted backup file.

---

## 2. Key handling

- The **full spending key never exists**. DKG produces independent FROST shares;
  signing reconstructs only a threshold signature.
- The wallet DB holds a **view-only** UFVK (`AccountPurpose::ViewOnly`). Spending
  is always authorized by FROST shares, never by a key in the DB.
- `Share` is an opaque Rust object. The Kotlin UI receives handles and public
  strings only (`identifier`, `group_key_hex`, `verifying_share_hex`). No FFI
  method returns the secret share.
- `share_export` / `share_import` are the only paths that serialize a share, and
  the output is always AEAD ciphertext.

---

## 3. Encryption at rest

Two independent layers:

1. **Share blob** — Argon2id (m = 19 456 KiB, t = 2, p = 1, 32-byte key) +
   XChaCha20-Poly1305, 16-byte random salt, 24-byte random nonce, magic
   `ZKFSHARE1` used as AAD (domain separation).
2. **Wrap secret** — a random 256-bit value, AES-256-GCM sealed by a
   non-exportable Android Keystore key (`zkf_local_wrap_v1`), stored in private
   preferences. The Keystore key never leaves the TEE/StrongBox.

Consequences:

- Copying the app's files to another device does not reveal a share (the
  Keystore key does not migrate).
- A wrong passphrase or a flipped ciphertext bit fails authentication
  (verified by tests).
- If the Keystore key is invalidated (factory reset, some OS upgrades), the app
  reports that the local vault key is gone and asks for a participant backup; it
  does not silently wipe or degrade.

**Gap:** the SQLite wallet DB is not separately encrypted at rest. It contains
viewing data (UFVK, notes, history), not spending keys; it lives in the app
sandbox. Encrypting the DB (SQLCipher) is a sensible next step for a production
build.

---

## 4. Nonce safety (the main way FROST breaks)

- `Signer::commit` creates fresh nonces in Rust; `sign_with_alpha` **consumes**
  them (`Option::take`) and sets the state to `Signed`. A second call returns
  `nonces already used` — even after a process restart the object cannot reuse
  them (the state is in memory and sessions are never persisted).
- The app creates **fresh `Signer` objects for every spend** and every session.
  This matters because each Orchard spend carries a different PCZT `alpha`;
  reusing one nonce pair across two different randomizers would leak the share.
  The implementation never reuses a `Signer` across spends.
- Sessions are ephemeral: after a crash or restart there is no session to
  resume, so a half-used nonce pair is simply discarded (safe).
- Tests: `nonce_reuse_is_rejected`, `restart_does_not_permit_nonce_reuse`
  (existing), plus the per-spend fresh-signer policy in the send flow.
- The signing package is keyed by **explicit participant identifiers**, so
  signing with shares 01+03 (not only 01+02) uses the correct FROST ids; a
  dedicated test covers it.

---

## 5. Signature verification is not weakened

- Each signature share is checked with `verifyShare` before aggregation.
- The aggregated signature is checked with `verifyFinal` against
  `rk = ak + α·G` and the PCZT sighash.
- `applySpendSignature` goes through the PCZT low-level signer, which verifies
  the signature against the spend's `rk`; a bogus 64-byte signature is rejected
  (test `pczt_signer_rejects_an_invalid_spend_signature`).
- Halo2 proving and the official extractor re-verify the Orchard bundle.
- No mock signatures, no "trust me" paths.

---

## 6. Network trust

- The app speaks to a stock `lightwalletd` over TLS (rustls + webpki roots,
  `ring` provider installed explicitly). It does **not** implement its own
  consensus or Orchard validation.
- `lightwalletd` is treated as untrusted for privacy: it sees the client's IP and
  the blocks requested. It cannot forge notes or signatures; the client verifies
  commitment trees and proofs.
- The server URL is user-visible and changeable; the default is
  `https://testnet.zec.rocks:443`.
- Broadcast requires an explicit confirmation dialog; the transaction bytes are
  sent as-is.

---

## 7. Data handling / logging

- No seed, share, nonce, FVK secret component, or passphrase is logged.
- The signing log stores only a sighash prefix, txid prefix, timestamp and
  status (public metadata).
- Error dialogs show the error text only; `vN=` UniFFI prefixes are stripped.
- Address clipboard copy is explicit user action.
- Screenshot protection (`FLAG_SECURE`) is enabled in **release** builds; debug
  builds stay capturable to collect test evidence. This is a deliberate,
  documented trade-off for the test APK.

---

## 8. Lifecycle / recovery

| Event | Behaviour |
|---|---|
| App restart | account JSON + sealed shares reload; wallet DB persists; sync resumes |
| Crash during signing | session/nonces are gone; restart with a fresh session |
| Missing participant | signing is refused until a second local share is imported |
| Lost device | vault is recoverable from any 2 participant backups; this device's share is gone |
| Keystore invalidated | explicit error, restore from backup |
| Corrupted backup | AEAD authentication failure, no partial import |

**Gap:** the DKG is in-process (all three shares are generated in one process
during creation). For a production multi-device vault, a networked DKG ceremony
and an authenticated signer channel are required; the app labels the local
second share as a test cosigner.

---

## 9. Self-audit checklist (Route F)

| Check | Result |
|---|---|
| Spending key absent from app/Kotlin/FFI | PASS — shares only, opaque objects |
| Share not serializable except encrypted | PASS — only `share_export` |
| Wrong passphrase rejected | PASS (test) |
| Tampered backup rejected | PASS (test) |
| Nonce reuse rejected | PASS (existing tests) |
| Fresh nonces per spend/alpha | PASS (by construction in `signProposal`) |
| Share verification before aggregation | PASS |
| Final signature verified under `rk` | PASS |
| Invalid PCZT signature rejected | PASS (test) |
| No secret logging | PASS (code review) |
| Testnet-only | PASS — `Network::TestNetwork` is a constant in the wallet layer |
| Broadcast requires confirmation | PASS (UI gate) |
| Release screenshots blocked | PASS (`FLAG_SECURE` unless debuggable) |

---

## 10. Residual risks / recommendations

1. **In-process DKG** — test-only. Implement a networked ceremony before real use.
2. **Wallet DB not encrypted** — add SQLCipher or an encrypted container.
3. **Backup passphrase strength** — Argon2id parameters are fixed at 19 MiB;
   consider a per-device calibration and a passphrase strength meter.
4. **No remote signer transport** — "Signing requests" is local-only; a real
   2-of-3 across devices needs an authenticated, replay-protected channel.
5. **Clipboard** — address only; consider auto-clearing.
6. **Test-only** — no mainnet path is compiled in, by design.
