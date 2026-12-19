# Frost Wallet — Threat Model

**Snapshot:** 2026-12-19 **22:15** (+05). The main flow is now **wired in source**: roster-bound
DKG (`dkgRunAuthenticatedBootstrap`), roster adoption (`rosterAdopt`), `distributedSignStartPczt`,
signer `peek`/`commit`/`reject`, hard review gate, encrypted requests, PCZT erase/TTL, one-share
default create, and legacy-seal retirement after a proven protected unlock. The checked-in
bindings/.so/APK are stale (20:19/20:24/20:25); no build/tests were run. "Wired (source)" is not
"present in the APK". The remaining critical gaps are trust-on-first-use slot allocation (with
bootstrap auto-confirm), conditional OS enforcement, plaintext local secrets, and unverified
change/padding classification. See `INDEPENDENT-REVIEW-2026-12-19.md` (final delta) and
`SECURITY_FIXES.md`.

**Final delta (22:15):** the main flow is now **wired in source**: roster-bound DKG
(`dkgRunAuthenticatedBootstrap`), roster adoption (`rosterAdopt`), `distributedSignStartPczt`,
signer `peek`/`commit`/`reject`, a hard review gate (`inspectedProposalOrRefuse`), encrypted
request payloads, PCZT erase/TTL, first-share default create, and legacy-seal retirement after a
proven protected unlock. The **checked-in bindings/.so/APK are still stale** (20:19/20:24/20:25)
and **no build/tests were run**. The body below is the 21:38 snapshot; the S1/S2/S4/S9/S22/S23/
S26 notes are updated inline. The remaining critical gaps are trust-on-first-use slot allocation
(the bootstrap auto-confirms the roster), conditional OS enforcement, plaintext local secrets,
and unverified change/padding classification.

**Scope:** the FROST core (`frost-core/`), the Android app (`android/`), the relay
(`frost-core/src/relay.rs`, `bin/zkf-relay.rs`), and the wallet path through `lightwalletd`.
This is a **testnet prototype**; mainnet is compiled out (`wallet_api.rs:55`).

**Method:** source reading only. No build, no test run, no dynamic analysis (per review
instructions). "Verified" below means "verified by reading the cited code", not "verified by
execution".

---

## 1. What the system is

A 2-of-3 (configurable n-of-m, 2..8) FROST wallet for Zcash Orchard. A DKG produces one
RedPallas signing share per participant and a group key `ak`. The wallet account is a
**view-only** Orchard UFVK; spending is authorized only by a threshold of FROST shares that
produce a randomized RedPallas spend-auth signature under `rk = ak + alpha·G`, where `alpha`
comes from the PCZT. A dumb TCP relay carries DKG and signing messages. `lightwalletd`
provides compact blocks and accepts broadcasts.

The full spending key never exists. The group key `ak` is public. The UFVK is present on
every participant device.

---

## 2. Assets

| # | Asset | Where it lives | If compromised |
|---|---|---|---|
| A1 | FROST share `s_i` | one device, encrypted blob (`Store.kt:175-179`) | one share alone cannot sign; `t` shares = theft of all vault funds |
| A2 | DKG round-2 package (contains a plaintext secret share) | in flight, per-recipient AEAD (`distributed.rs:263-313`) | leak of all shares (catastrophic) |
| A3 | FROST nonces `(d_i, e_i)` | Rust `Signer`, memory only (`uniffi_api.rs:358-425`) | reuse leaks the long-term share |
| A4 | Group key `ak` | public (address, UI, `Settings` line 1790) | none by itself |
| A5 | Orchard UFVK (`ak‖nk‖rivk`) | every device's account JSON + wallet DB | full history, amounts, memos; no spending |
| A6 | Room passphrase | user memory, typed per ceremony | **root secret**: room key + ability to occupy participant slots (see S2) |
| A7 | Room key | derived, never sent (`distributed.rs:41-54`) | opens sealed X25519 keys, allows impersonation/slot occupancy |
| A8 | Backup passphrase | user memory | decrypts an exported share |
| A9 | Exported share backup | user-chosen file/SAF | one share; two backups = theft |
| A10 | Wrap secret | Android Keystore-sealed prefs (`Store.kt:134-152`) | decrypts the local share blob |
| A11 | Wallet DB (`wallet.db`) | app-private files, **not encrypted** | viewing data (history, notes, memos) |
| A12 | PCZT | initiator's memory/DB | contains FVK, witnesses, note data; spending still needs signatures |
| A13 | Transaction intent (recipient, amount, memo, fee) | UI globals in `MainActivity` | if not bound to the signed bytes, the user approves one thing and signs another |
| A14 | Room id | public, derived from the passphrase; shown in UI (`MainActivity.kt:1985-1990`) | offline passphrase verifier (S3) |
| A15 | Signing log | plaintext prefs, public metadata only (`MainActivity.kt:2128-2138`) | low |
| A16 | Ed25519 device identity seed | `files/wallet/device_identity.json`, **plaintext hex, 0600** (`identity.rs:216-249`) | roster/invite/envelope impersonation; not spending |
| A17 | Inspected PCZT record | `files/wallet/rooms/<room>/requests/<id>.json`, plaintext (`request_guard.rs:153-205`) | FVK, witnesses, note data, transaction graph on the signer device |
| A18 | Roster | `files/wallet/rooms/<room>/roster.json`, plaintext (`roster.rs:400-430`) | public identities/ak/address/verifying shares; local tamper is limited by the share binding |
| A19 | Local audit log | `wallet/audit.log`, plaintext hash chain (`AuditLog.kt`) | local tamper-evident only; not anchored |

---

## 3. Actors and capabilities

| Actor | Capability assumed | Not assumed |
|---|---|---|
| **Malicious coordinator / initiator** | holds one share; controls the `sreq`/`spkg` messages it publishes; can call the FFI directly; can pick any `(message, alpha)` | cannot forge another participant's signature share |
| **Malicious participant (signer)** | holds one share; can publish commitments/shares; can join the relay under any participant number; can know the passphrase | cannot decrypt another recipient's `p2` (unless it also has that recipient's ephemeral key) |
| **Colluding participants ≥ t** | threshold shares | — (this is the definition of compromise) |
| **Relay (honest-but-curious)** | sees all messages, room ids, `from`/`to`/`seq`/sizes/timing; can store/replay | does not know the passphrase or room key |
| **Relay (malicious / MITM)** | all of the above + can drop, reorder, duplicate, inject, relabel `from`, lie in `hello.last` | cannot open sealed keys or `p2` without the room key |
| **Relay + passphrase** | as malicious relay + room key | — (equivalent to S2) |
| **lightwalletd** | chooses which blocks/tree states to serve, can lie about height/balance, can censor broadcast, sees client IP and scanned ranges | cannot forge notes that decrypt under the UFVK, cannot forge spend signatures, cannot alter a locally built PCZT |
| **Network observer** | sees TCP metadata and ciphertext | cannot decrypt `p2` or the share blobs |
| **Stolen/lost device** | has the device, possibly unlocked; may extract app files | Keystore key does not migrate off the device |
| **Backup thief** | has a backup file | needs the backup passphrase |
| **Auditor / view-key holder** | has the UFVK (or `ak` + room id, see S15) | cannot spend |
| **Insider / build supply chain** | controls the app build or a dependency | — |
| **OS / root / Keystore** | can read app memory/files, invoke app code, use non-auth-bound Keystore keys | cannot export a hardware Keystore key |
| **Reorg** | chain re-orgs, transactions re-mined or dropped | cannot forge signatures |

---

## 4. Trust boundaries

```
[user] --passphrase--> [device A: Rust core + Keystore + SQLite]
                         |  ^
             plaintext TCP |  | (relay is untrusted)
                         v  |
                    [relay: in-memory log per room]
                         ^  |
                         |  v
[device B: Rust core + Keystore + SQLite] --TLS--> [lightwalletd] --> [Zcash chain]
```

- **Device boundary:** shares, nonces, wrap secret, and the plaintext PCZT never cross it.
  Only public values (commitments, signature shares, group key, UFVK-derived address, room id)
  and `p2` ciphertext cross.
- **Relay boundary:** confidentiality of `p2` and peer keys is cryptographic; availability is
  not (drop/reorder = timeout); authenticity of `from` and `seq` is *not* cryptographic — the
  client trusts the relay's attribution (`relay.rs:139-154`).
- **lightwalletd boundary:** untrusted for integrity of the *view* (balance/history/height)
  and for availability; trusted only to deliver blocks that the client validates
  (commitment trees, trial decryption, proofs at extraction).
- **OS boundary:** the app relies on the Android sandbox and Keystore; it does not defend
  against a rooted/compromised OS (see `ANDROID-KEY-STORAGE.md`).

---

## 5. Scenarios

Legend: **C**ritical / **H**igh / **M**edium / **L**ow. "Now" = protection in the snapshot.

### S1. Malicious participant asks an honest signer to co-sign an arbitrary transaction — **C (theft)**

**Preconditions:** the attacker is one of the participants (has a share); an honest signer is
online and in "Signer: wait for request".

**Flow (main path, final):** the attacker (a participant) starts a roster-bound session with
`distributedSignStartPczt`; the request carries the PCZT encrypted under the room key. The
honest signer's `distributed_sign_peek` decrypts and inspects it, and the Android review screen
shows the parsed recipient/amount/fee/memo/outputs. The user must approve; `commit` re-inspects
the stored PCZT and checks the approved intent and the package message before consuming nonces.
A malicious package or a different message is refused (`distributed.rs:1492-1530`). With 2-of-3,
the attacker's share + the honest share can still sign **a transaction the honest user approved**
— that is the intended threshold model.

**Legacy path (diagnostics only):** `distributed_sign_participate` now inspects the PCZT and
checks message/alpha/slot (`distributed.rs:767-859`), so a request cannot carry an arbitrary
message that disagrees with the PCZT. It still signs **without a user review screen**, and the
legacy initiator sends no PCZT, so the pair is incompatible. A custom peer that sends a clear
PCZT could obtain a share without the user seeing the transaction; keep the legacy path disabled.

**Impact:** on the main path the signer can see and refuse; on the legacy path the automated
checks limit the transaction to one described by the PCZT, but there is no user approval.

**Residual:** remove the legacy path from diagnostics; do not accept clear requests; add an
executed end-to-end test. See `TRANSACTION-REVIEW.md`.

**Status:** main path **wired in source** (not in the built APK; tests not run); legacy path
automated-only and incompatible.

### S2. A passphrase holder occupies ≥ t participant slots during DKG — **C (theft)**

**Preconditions:** the attacker knows the room passphrase (a legitimate participant, a
colluding party, or someone who cracked it — S3) and can connect before/with the honest
devices.

**Flow (legacy path, used by the app):** the relay assigns a participant number from the `join`
message; authentication is the passphrase only (`relay.rs:81-99`). The legacy DKG accepts any
`p1` from any distinct `from` until `max_signers` ids are seen (`distributed.rs:419-442`);
nothing binds `from` to a key or identity. The attacker opens connections as, say, 2 and 3,
publishes a sealed X25519 key and a `p1` for each (it can, because it has the room key), receives
`p2` addressed to both, and runs `part3` twice. It ends with shares 2 and 3 — a threshold for
2-of-3. The honest device 1 also finishes and sees a normal-looking vault.

**Impact:** total fund theft. The honest user sees "2 of 3" and a valid address; the attacker
holds the other two shares.

**Now (final):** distributed vault creation uses `dkgRunAuthenticatedBootstrap`
(`MainActivity.kt:2871`; `distributed.rs:2209-2324`). It exchanges signed roster hellos, binds
each slot to one Ed25519 identity, rejects duplicate slots/identities, and then runs the
authenticated DKG. Existing vaults use `rosterAdopt` (`2345`), which checks the group key and
verifying share and never rebinds a slot. The relay's duplicate-slot check (`relay.rs:104-118`)
still stops only the same slot twice.

**Residual:** slot allocation is **trust-on-first-use/social**. The cryptography makes the
binding visible as a fingerprint, but one person with two identities/devices can occupy two
slots. The bootstrap **auto-confirms** the roster hash (`MainActivity.kt:2913-2919`), so the
out-of-band comparison can be skipped. The initiator does require a confirmed roster hash
(`SigningPreconditions`), but the bootstrap path arms it automatically. The UI warns when a
device holds ≥ threshold shares (`deviceShareWarning`), not before.

**Status:** authenticated DKG/roster **wired in source** (not in the built APK; tests not run);
slot occupancy is **not prevented**, only made visible; auto-confirm weakens the defense.

### S3. Offline recovery of a weak room passphrase — **H (enables S2)**

**Flow:** `room_id = Argon2id(passphrase, fixed salt "zkf-route-g-v1")[0..16]`
(`distributed.rs:41-54`); the room id is shown in the UI and sent to the relay
(`distributed.rs:58-60`, `MainActivity.kt:1985-1990`). The room id is a **verifier** for the
passphrase: anyone who sees it can test candidate passphrases offline. Argon2id is m=19 MiB,
t=2, p=1 — the OWASP minimum, not a high-security setting. The app only enforces
`length >= 8` (`MainActivity.kt:1907`). The demo passphrase `<demo-room-passphrase>` is exactly the
kind of string that falls.

**Impact:** learned passphrase → S2 (new DKG with the same passphrase), impersonation as any
participant, and decryption of sealed peer keys (which are public anyway). Past `p2` remains
confidential (ephemeral ECDH), but future ceremonies are exposed.

**Now:** no PAKE, no random room code, no passphrase strength gate beyond length, no rate
limit, no salt per room.

### S4. Stolen/unlocked device in the default "create vault" mode — **C (theft)**

**Flow (final):** `showCreate` defaults to **one** share (`isChecked = false`,
`MainActivity.kt:685-707`); the other generated demo shares are not saved, so the local vault can
receive but not sign alone. The "DEV ONLY: keep a second participant share" option stores two
shares and reaches the threshold; `deviceShareWarning` (`1088-1094`) warns whenever a device holds
≥ threshold shares. A device can also reach the threshold by importing shares.

**Impact:** a device holding ≥ threshold shares can spend alone; the warning does not prevent it.
The default one-share vault cannot sign alone, but is also not a working distributed vault (the
other shares were discarded; use the roster-bound DKG to involve other devices).

**Now:** on API 30+ the wrap secret is sealed with an **auth-bound** Keystore key and the app
prompts before each share use; the legacy non-auth copy is retired after a proven protected
unlock (`MainActivity.kt:4000-4027`). Before retirement, and on API 24–29, the legacy copy/app
prompt is weaker. `sealHonestyLine` states this in the UI.

**Status:** default two-share create **fixed in source**; the dev/imported case is **warned,
not prevented**; OS enforcement is conditional on API 30+ and retirement.

### S5. Stolen device with one share + stolen backup — **H (theft)**

**Preconditions:** two different shares (device + backup, or two backups). Backups are
Argon2id + XChaCha20-Poly1305 (`wallet_api.rs:724-777`) with a user passphrase (UI minimum 8).

**Now:** AEAD is sound; the weak link is the passphrase and the fact that a participant may
hold backups of several shares. No attempt throttling exists offline (Argon2id is the only
cost).

### S6. Malicious relay without the passphrase — **M (availability + metadata)**

**Can:** read room ids, participant numbers, `p1`, commitments, signature shares, message
sizes/timing; drop/reorder/duplicate; relabel `from`; lie in `hello.last`; inject JSON;
send huge lines (client `read_line` is unbounded, `distributed.rs:94`); grow the room log
(100k messages × up to 1 MiB, `relay.rs:126,151`); reset the room (in-memory, `relay.rs:17-21`)
to destroy `seq` history.

**Cannot:** open sealed keys or `p2`; produce a valid signature (needs `t` shares); forge a
`p1` that leads to a usable share for itself (it cannot receive `p2`).

**Impact:** DoS, metadata leakage, and — combined with a participant — S1.

**Replay:** the signer skips `sreq` with `seq <= hello.last` (`distributed.rs:651-656`), but
there is no persistent replay cache and no expiry; a malicious relay that lies about `last`
can replay an old, never-completed request to a waiting signer. Combined with a malicious
initiator, an old ceremony can be completed later without a fresh approval.

### S7. Malicious lightwalletd — **M (privacy, display, availability)**

**Can:** see IP + scanned address ranges; lie about height/balance/history; withhold blocks;
censor broadcast; serve an old tree state (tx may fail/expire).

**Cannot:** forge a note that decrypts under the UFVK; forge a spend signature; alter the
locally built PCZT. Halo2 proving and the official extractor re-verify the bundle
(`route_d.rs:54-92`).

**Impact:** wrong balance/status on screen, censorship, privacy loss. No direct fund loss.

**Note:** a malicious backup can set `account.server` to an attacker's server
(`Store.kt:217-232`; the server is used at `MainActivity.kt:289,298`), so "join with a
backup" also imports a network endpoint.

### S8. Backup theft + weak passphrase — **H (one share)**

As S5. A share alone cannot sign, but it is half of a 2-of-3. The backup also contains the
account JSON (address, FVK, server), so the thief learns the vault and its history.

### S9. Keystore invalidation / factory reset — **M (loss; now mostly reported)**

**Flow:** `WalletStore.load` now reads only the account and does **not** decrypt shares
(`Store.kt:157-162`); `shareFor()` decrypts on demand and requires an unlocked wrap secret. A
Keystore failure is classified by `KeystorePolicy` (`SecretAccess.kt:38-110`) and surfaced by
`authorizeSecrets`/`handleSealError` (`MainActivity.kt:3269-3422`); shares are not deleted.
This fixes the previous silent "0 signers" behavior.

**Residual:** a migrated vault keeps the legacy non-auth seal until a protected unlock proves
the auth-bound key can decrypt a share; `retireLegacySealAfterProvenUnlock`
(`MainActivity.kt:4000-4027`) then deletes it. Before retirement (and always on API 24–29)
`handleSealError` can fall back to the weaker seal. After retirement, a Keystore failure is
reported and a backup is the only recovery. No fund loss if a backup exists.

### S10. Malicious or mismatched backup file — **M**

- `importPackage` accepts the JSON's `account` and only checks that an existing vault has the
  same `fvkHex` (`Store.kt:218-232`). It does **not** check that the imported share belongs to
  that account (group key vs `ak`). A mismatched pair imports silently; signing then fails at
  `apply_spend_signature` (safe), but a *consistently attacker-made* vault (attacker's account
  + attacker's share) can be handed to a victim who deposits into it; the attacker holds the
  other shares. This is a social-engineering boundary: a backup file is a trust anchor.
- `participant` from the JSON is used directly as a filename:
  `File(sharesDir, "$participantId.bin")` (`Store.kt:175-179`). `participantId` is not
  validated, so `../...` writes outside `shares/shares`. Impact is confined to app-private
  storage, but it can corrupt other files (low/medium).
- `share_import` indexes attacker-controlled length fields; on 32-bit builds
  `4 + kp_len` can overflow (`wallet_api.rs:810-820`). 64-bit builds are the shipped targets
  (x86_64/arm64), so this is low.

### S11. Reorg / expiry — **L–M**

The UI treats `mined_height` as final; no reorg handling beyond the wallet DB's own logic.
A transaction signed minutes ago may become invalid if its anchor/expiry passes (PCZT
`lock_time`/expiry is not surfaced). No fund loss beyond a failed/duplicated payment attempt;
the user must re-propose.

### S12. Supply chain / build — **H (unbounded)**

- `pczt`, `zcash_client_*`, `zcash_keys` are pinned to a **git fork**
  (`horizontalsystems/librustzcash` rev `193a8d49…`, `frost-core/Cargo.toml`); `reddsa 0.5.2`,
  `frost-core 3`, `orchard 0.16`, `uniffi 0.28`, JNA 5.14 (`android/app/build.gradle.kts`).
- No `cargo vet`/`cargo audit` evidence, no vendored Rust crates for the app (only a
  `walletkit-patch/` unrelated to this build), no reproducible build, no APK signature
  attestation. A compromised dependency or build machine owns every share.
- The Android layer has **71 JVM policy tests** (`android/app/src/test`) but **no instrumentation
  tests**, and none were run for this review; the new Rust modules have 84 tests (also not run).
  A Kotlin/UI regression would not be caught by the JVM tests.

### S13. Rooted / compromised OS — **H (one or two shares)**

Keystore keys are not exportable, but the app process can be made to use them; memory holds
decrypted shares and nonces during signing. No root/tamper detection, no Play Integrity, no
attestation. On the default single-device vault this is two shares = theft.

### S14. Auditor / view-key holder — **M (privacy)**

There is no scoped/expiring view key and no view-key export UI. Anyone given the UFVK (or the
account JSON / wallet DB) sees all history, amounts and memos forever. `DiagnosticsActivity`
prints the FVK on screen (`DiagnosticsActivity.kt:60-69`) and the debug build is not
`FLAG_SECURE`.

### S15. Deterministic UFVK from public-ish values — **M (privacy)**

`deterministic_viewing_material(ak, room_id)` derives `nk`/`rivk` from the group key and the
**public** room id (`vault.rs:49-71`, `distributed.rs:484-496`). Both inputs are treated as
non-secret: `ak` is shown in Settings (`MainActivity.kt:1790`) and the room id is shown in the
Signing screen and sent to the relay. Consequences:

- The UFVK is not an independently protected secret; it is reproducible from values the app
  displays/sends. Anyone who obtains `ak` + room id can reconstruct the FVK and watch the
  vault forever.
- The FVK cannot be rotated without changing the address/vault.
- The relay sees the room id but not `ak`; linking them requires `ak` from another source. The
  risk is real for screenshots, logs, former participants, and any interface that publishes
  `ak` (the demo report prints it).

`createVault` uses random viewing material (`choose_viewing_material`), so this applies to the
distributed path.

### S16. Duplicate view-only account import — **M (display)**

`wallet_import_vault` does not check for an existing account with the same UFVK
(`wallet_api.rs:201-288`). `wallet_status` sums balances across **all** accounts
(`wallet_api.rs:404-414`), and `wallet_propose_pczt` spends from the first account
(`wallet_api.rs:512-516`). Importing the same UFVK twice (e.g. "Join with participant backup"
on a device that already has the vault, `MainActivity.kt:752-775`) can double-count the
balance. Whether the SDK deduplicates internally is **not verified**. Display-only, but it
undermines the "honest balance" claim.

### S17. Invoice marked paid by an unrelated deposit — **M (money-adjacent)**

`showHistory` marks an invoice paid by the first incoming row with `delta >= amount` and
`height > tip` (`MainActivity.kt:1392-1399`); it does not match sender, memo, or a unique
invoice id. Any incoming payment ≥ the invoice amount after creation marks it paid. The UI
then shows "confirmed" (`MainActivity.kt:1416`). This is a heuristic, not payment
reconciliation.

### S18. Quantum / harvest-now-decrypt-later — **out of app scope**

Zcash note encryption is not post-quantum (project-level fact, `CLAUDE.md`). The app adds no
PQ layer to the wallet path. Not a Frost Wallet regression; listed for completeness.

### S19. Identity-key theft — **M (impersonation)**

The Ed25519 device identity is stored as **plaintext hex** in a 0600 file
(`identity.rs:180-249`), not under the Keystore. An attacker who reads it can sign relay
envelopes, invites and roster messages as that device. This does not move funds (the FROST share
is separate), but it can impersonate the device in a DKG/signing ceremony and cause a denial of
service or a roster substitution if the peers do not compare fingerprints. See
`ANDROID-KEY-STORAGE.md` §7.

### S20. PCZT retention on the signer — **M (privacy), reduced**

`RequestStore.claim` persists the full PCZT as plaintext JSON (`request_guard.rs:153-205`).
`mark_committed`/`mark_rejected` erase it and `sweep` removes payloads older than 24 h
(`request_guard.rs:240-315`). The residual is the plaintext window until the decision/TTL and
the lack of explicit file permissions. The signer already has the UFVK; the relay no longer
sees the PCZT (encrypted request).

### S21. Auth-gate bypass via the retained legacy seal — **H until retired**

`migrateToAuth` keeps the old non-auth `wrap` (`Store.kt:263-273`); `unlockLegacy()` is public and
`handleSealError` can offer it. After the first successful **protected** unlock that decrypts a
share, `retireLegacySealAfterProvenUnlock` deletes the legacy copy (`MainActivity.kt:4000-4027`).
An attacker with code execution can use the legacy copy only **before** retirement; after it, on
API 30+, the OS auth gate covers the only local wrap secret. API 24–29 has no OS gate. See
`ANDROID-KEY-STORAGE.md` §2.3.

### S22. Review fail-open — **fixed in source**

`inspectedProposalOrRefuse` (`MainActivity.kt:1654-1678`) returns null and shows the reason on any
inspection/sighash failure; both `signProposal` (`1700`) and `signDistributed` (`3600`) stop.
The raw-address bug was fixed at 21:42 (`vaultAddressForInspection`). Residual: no executed UI
test; change/padding classification remains unverified. See `TRANSACTION-REVIEW.md`.

### S23. Distributed send — **fixed in source; artifact stale**

The main send uses `distributedSignStartPczt` (`MainActivity.kt:3646`), the signer uses
`peek`/`commit`, and the request carries an encrypted PCZT. The checked-in bindings/.so/APK are
stale (20:19/20:24/20:25), so the current APK detects the missing FFI and refuses; no build was
run. The legacy `distributed_sign_start` still sends no PCZT and is diagnostics-only.

### S24. Trust-on-first-use slot allocation / roster substitution — **C (theft), not prevented**

The roster binds a slot to an identity, but the first valid identity that answers gets the slot.
A person with two identities/devices (or a passphrase holder) can occupy two slots. The
bootstrap **auto-confirms** the roster hash (`MainActivity.kt:2913-2919`), so the initiator can
sign without the user comparing fingerprints; `showRoster` has the checkbox, but the bootstrap
path has already armed it. `rosterAdopt` never rebinds an existing slot, which is good, but it
cannot prove "one person, one device". See `DKG-AUTHENTICATION.md` §2/§4.

### S25. Relay still unbounded / unauthenticated (new detail) — **M**

The relay forwards signed envelopes and rejects a second live connection for the same slot, but
has no TLS, client auth, rate limit, room expiry or memory cap (100k messages × up to 1 MiB);
the client `read_line` is unbounded (`distributed.rs:100`). A malicious relay can still DoS,
observe metadata, and replay (the request guard protects signing, not DKG liveness).

### S26. Signing request privacy — **fixed for the main path; metadata remains**

`SignRequest::encrypted_payload` (`distributed.rs:1322-1348`) puts the PCZT, intent, sighash,
alpha, vault key, roster digest and thresholds into one XChaCha20-Poly1305 ciphertext under the
room key (AAD room+request id); `parse_encrypted` refuses plaintext. The relay sees the wrapper
(`v`, purpose, initiator, session_id, `enc`), message size/timing, and plaintext `sreject`
reasons. The legacy `parse_req` still accepts a clear PCZT for compatibility, and a custom peer
can send one. Tests exist (`request_privacy.rs`), not run. See `TRANSACTION-REVIEW.md` §1.5.

---

## 6. Guarantees, by class

### 6.1 Cryptographic guarantees (hold if the libraries are correct)

| Guarantee | Evidence |
|---|---|
| Threshold: fewer than `t` shares cannot produce a valid signature | FROST over RedPallas; `one_participant_cannot_sign` (`tests/signing.rs:85-116`), `ffi_single_signer_cannot_reach_threshold` (`tests/uniffi_api.rs:70-95`) |
| Any `t`-subset signs; signature verifies under `rk` | `any_two_of_three_can_sign_and_verifies_under_rk` (`tests/signing.rs:73-82`), `ffi_2_of_3_end_to_end` |
| `rk = ak + alpha·G` is checked against the PCZT | `pczt.rs:46-53`, `pczt.rs:81-83` |
| Per-share verification before aggregation | `sign.rs:94-129`; app checks local shares; `frost_rerandomized::aggregate` verifies inside (`sign.rs:131-147`) |
| Final signature verified before use | `distributed.rs:1758-1764`; `MainActivity.kt:1643-1644` |
| Nonce one-shot | `Signer` state machine (`uniffi_api.rs:416-486`); `ffi_2_of_3_end_to_end` second sign fails; `nonce_reuse_is_rejected`, `restart_does_not_permit_nonce_reuse` (store, test-only) |
| `p2` confidentiality | ECDH + HKDF-SHA256 + XChaCha20-Poly1305, AAD room/from/to (`distributed.rs:287-350`) |
| Sealed peer keys | XChaCha20-Poly1305 under room key, AAD room/participant (`distributed.rs:225-266`) |
| Intent binding | canonical `SHA-256("zkf-frost-tx-intent-v2" ‖ …)` (`intent.rs:162-195`); signer re-inspects and checks sighash/intent/alpha/session (`distributed.rs:1327-1362`); commit re-checks (`1436-1458`); tests exist (`tx_review.rs`, `signing_security.rs`), not run |
| Package message before nonces | `distributed.rs:1492-1530`; `sign_with_alpha_checked` (`uniffi_api.rs:469-486`); test `coordinator_package_message_mismatch_is_refused` exists, not run; **not in the stale binding** |
| Signed envelopes / roster membership | `identity.rs:315-372`; `roster.verify_membership` (`roster.rs:363-379`); `peer_envelope` (`distributed.rs:832-854`); `identity.rs`/`roster_adopt.rs` tests exist, not run |
| Request/session one-shot | `request_guard.rs:174-315`; `signing_security.rs` tests exist, not run |
| Backup confidentiality/integrity | Argon2id + XChaCha20-Poly1305, magic as AAD (`wallet_api.rs:724-824`); tests `wrong_passphrase_is_rejected`, `tampered_backup_is_rejected` |
| Invalid PCZT signature rejected | `pczt_signer_rejects_an_invalid_spend_signature` (`tests/wallet.rs:106-129`) |
| Real proofs and extraction | `route_d.rs:54-92`; proven end-to-end on testnet (report, not re-run here) |

### 6.2 Android OS guarantees

| Guarantee | Caveat |
|---|---|
| Keystore key non-exportability | hardware-backed only if the device provides it; the app never checks `KeyInfo.isInsideSecureHardware` / StrongBox |
| App sandbox file isolation | broken by root/OS compromise; the demo APK is `debuggable` |
| `allowBackup="false"` (`AndroidManifest.xml:7`) | prevents cloud/ADB backup of app data |
| Per-use user auth (API 30+) | real for the auth-bound `wrap2` key (`AuthSealer.kt:59-76`); the legacy `wrap` is retired after a proven protected unlock (`MainActivity.kt:4000-4027`); **before retirement (and on API 24–29) it is a bypass** |
| Device-credential + `CryptoObject` prompt | implemented (`BiometricGate.kt`); device/OS behavior not verified |
| Keystore invalidation | reported by `KeystorePolicy`; the legacy copy can still be used as a fallback |

### 6.3 Application-level guarantees (UI/model, not cryptography)

| Claim | Reality |
|---|---|
| "Any two can approve a payment" | on the main path the signer reviews and approves the parsed intent; the legacy path signs automatically without a review screen (S1) |
| Roles 01=director, 02=accountant, 03=backup | app-level labels with a correct disclaimer (`Roles.kt`); no cryptographic enforcement |
| "Signers 2 of 3" on review | from account config, not from the PCZT |
| "no single phone can move the money" | removed; a device with ≥ threshold shares can sign alone and is warned (`deviceShareWarning`), not prevented (S4) |
| "Verified under ak: true" | true for the test digest (`alpha=0`), not a transaction |
| "Review-first signer inspects the PCZT" | wired in source (`inspectedProposalOrRefuse`, `peek`); the checked-in APK is stale and fails closed (S22/S23) |
| Invoice "confirmed" | heuristic (S17) |
| Local audit log | tamper-evident only against an attacker who cannot rewrite the chain; not consensus (S19) |

### 6.4 Assumptions (explicitly *not* guaranteed)

1. The signer's operator reviews what is signed — **true on the main path** (hard gate + review
   screen); **false on the legacy path**, which signs automatically without a review screen (S1).
2. The relay is untrusted for confidentiality — **true** for `p2`/keys; **false** for
   authenticity of `from`/`seq` (now signed envelopes, but the DKG liveness is not) and for
   availability.
3. `lightwalletd` is untrusted for integrity — **true** for spends; **false** for the displayed
   view.
4. Participants are honest — **not assumed** by FROST; the approval model still assumes the
   second signer can see the transaction.
5. The device OS is not compromised — assumed.
6. The code has been independently audited — **false**; there is no external audit.

---

## 7. Top residual risks (ranked)

1. **Trust-on-first-use slot allocation (S2/S24):** the roster binds slots to identities, but a
   first-responding attacker can take a slot; the bootstrap auto-confirms the roster hash, so the
   out-of-band fingerprint check can be skipped. Not prevented.
2. **Conditional OS enforcement (S21):** the auth-bound key is API 30+; the non-auth legacy copy
   remains until a proven protected unlock. On API 24–29 the gate is app-level only.
3. **Legacy signer has no user review (S1):** the legacy path inspects the PCZT but signs
   automatically; the legacy initiator is incompatible, so the shipped path is dead rather than
   safe. A custom peer can still send a clear PCZT.
4. **Weak room passphrase + public room id (S3):** offline cracking enables S2.
5. **Unbuilt/unexecuted artifact (S12):** 84 Rust + 71 JVM tests exist, but none were run; the
   bindings/.so/APK are stale; no independent audit/reproducible build.
6. **Plaintext local secrets (S15/S19/S20):** identity seed, wallet DB, request-store PCZT until
   commit/reject/24 h; deterministic UFVK.
7. **Change/padding classification (S25):** one external address; internal-scope change or
   padding can make a real PCZT unsignable or misstate the amount.
8. **No transaction expiry/height (S6):** only a 24 h storage TTL; no height binding.
9. **Backup-as-trust-anchor (S10):** a malicious backup can define the vault and the server.
10. **No policy layer** (limits, allowlists, velocity, per-recipient confirmation); no post-sign
    decoded re-check; the relay still sees reject reasons/sizes/timing.

---

## 8. What this model does not cover

- Zcash consensus, Orchard circuit soundness, `librustzcash`/`pczt` correctness, and
  `lightwalletd` implementation — assumed correct but not audited here.
- WalletKit/Unstoppable integration — the app is standalone (see `ROUTE_F_AUDIT.md`).
- Mainnet operation — not compiled in (`wallet_api.rs:55`).
- Physical coercion, legal compulsion, and supply-chain attacks on the device vendor.
- The code after 22:15 — see `INDEPENDENT-REVIEW-2026-12-19.md` (final delta) and
  `SECURITY_FIXES.md` for the wired/primitive/absent table.
