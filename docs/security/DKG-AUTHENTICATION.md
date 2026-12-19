# Frost Wallet — DKG Authentication (final state)

**Snapshot:** 2026-12-19 **22:15** (+05). This replaces the 21:38 version. The authenticated DKG
is now wired in source:

- **distributed** vaults: `dkgRunAuthenticatedBootstrap` (`MainActivity.kt:2871`; Rust
  `dkg_run_authenticated_bootstrap`, `distributed.rs:2209`). The local **Create shared
  vault** flow still uses the in-process `runDkg` and saves one share by default; it is a
  receive-only demo, not a distributed vault. The legacy network `dkgRun` is behind a developer
  danger button (`MainActivity.kt:2960`).
- existing/legacy vaults: `rosterAdopt` (`MainActivity.kt:2362`; Rust `roster_adopt`,
  `distributed.rs:2345`);
- roster display/fingerprints/confirmation: `showRoster` (`MainActivity.kt:2200`),
  `RosterSummary`/`RosterAdoptions` (`Roster.kt`), `rosterState` (`distributed.rs:2552`);
- the main signing initiator is `distributedSignStartPczt` (`MainActivity.kt:3646`).

**Artifact caveat:** bindings (20:19), `.so` (20:24), APK (20:25) predate this code. No build was
run. The current APK detects the missing FFI and refuses the roster-bound path with a clear
message; it does not silently fall back to the legacy DKG.

---

## 1. Room and transport

`room_id/room_key = Argon2id(passphrase, fixed salt)` (`distributed.rs:45-60`); the relay sees
the room id, participant slots, message kinds/ids/sizes/timing. It cannot decrypt DKG `p2`
(per-recipient X25519 + HKDF + XChaCha20-Poly1305, `270-350`), and it forwards but does not
verify the Ed25519 envelopes (`relay.rs:156-181`).

The relay rejects a second **live** connection for the same participant slot
(`relay.rs:104-118`). This is liveness only; it does **not** stop one party from using slots 2
and 3 with two identities.

---

## 2. New vault: signed roster hellos + authenticated DKG

`dkg_run_authenticated_bootstrap` (`distributed.rs:2209-2324`):

1. Every device publishes a signed `RosterHello` (`roster_hello.rs`) containing purpose
   `bootstrap`, a ceremony id derived from room + `(n,t)`, the room, its slot and its Ed25519
   identity public key.
2. `collect_roster_hellos` (`2107-2189`) verifies the relay envelope + the hello signature,
   rejects a slot outside the roster, a slot changing identity, and one identity in two slots
   (`roster_hello::check_binding`).
3. It waits for **all** `max_signers` slots. A missing device aborts the ceremony.
4. It builds the slot→identity roster, validates slots/identities
   (`roster::validate_roster_slots`), creates a self-signed invite for this device/slot/ceremony
   and runs the normal `dkg_run_authenticated` (`869-1160`): signed `key`/`p1`/`p2`, ceremony id
   + roster hash checks, duplicate detection, transcript hash, roster save with verifying
   shares.
5. The app reads `rosterState` and shows the roster hash/fingerprints.

**What this authenticates:** each slot is bound to one device identity; messages cannot be
re-attributed by the relay; a second identity cannot take an already-bound slot; duplicate
slots/identities abort. Tests exist (`tests/roster_adopt.rs`,
`authenticated_dkg_runs_over_a_real_relay`, `bootstrap_roster_then_authenticated_dkg`), but were
**not run**.

**What it does not prevent:** one person/device holding two identities can occupy two slots. Slot
allocation is a social decision; the cryptography only makes the binding visible as a
fingerprint. The Rust doc says this explicitly (`2201-2207`).

### 2.1 The bootstrap auto-confirms the roster

After a successful bootstrap the app calls `RosterAdoptions.state.begin(hash)` and immediately
`confirm(hash)` (`MainActivity.kt:2913-2919`). The confirmation is memory-only and is meant to
represent an out-of-band fingerprint comparison; auto-confirming means the initiator can sign
without the user actually comparing fingerprints. The `showRoster` screen still offers the
manual confirmation, but the bootstrap path has already armed it.

**Residual:** the bootstrap is trust-on-first-use for slot allocation. If an attacker with the
passphrase joins as one of the slots before the real device, the roster binds the attacker; the
honest user must notice the fingerprint mismatch. Auto-confirm weakens that check. Recommended:
do not auto-confirm; require the explicit compare/confirm step after the ceremony.

---

## 3. Existing vaults: roster adoption

`roster_adopt` (`distributed.rs:2345-2548`):

1. Checks the local share's slot and that its verifying share matches its own public package.
2. Loads an existing roster if present; a roster for a different `ak`/`(n,t)` is refused.
3. Publishes a signed `RosterHello` (purpose `adopt`, ceremony id = `adopt_ceremony_id(ak)`,
   group key and verifying share included).
4. Collects until a quorum of `threshold` devices (plus a 900 ms settle window); fewer than
   `threshold` fails.
5. Per-hello checks: same group key, matching verifying share, distinct slots/identities.
6. Merges with existing bindings: **existing bindings are never changed**; missing slots may be
   added (`roster_hello::merge_bindings`).
7. Builds the roster, keeps the existing address or derives it from the share, writes the
   summary with fingerprints (`summary_json`).

The app shows the fingerprints and requires the user to tick "I compared these fingerprints
with the other participants out of band" before `confirm` (`showRoster`, `2207-2248`).
`RosterAdoptions` is memory-only; after a restart the user must load the roster and confirm
again. The initiator refuses to sign until the confirmed hash matches
(`SigningPreconditions.kt:52-60`).

**Residual:** a device holding two shares can adopt both slots (no "one person, one device"
proof); the UI only warns (`deviceShareWarning`, `MainActivity.kt:1088-1094`). Missing slots
block signing until their devices adopt.

---

## 4. Signing-time authentication

`distributed_sign_peek/commit` (`1540`, `1672`) require:

- a local identity that is the roster identity for the slot;
- a share whose `ak` and verifying share match the roster;
- a signed request envelope from a roster member, with `initiator == envelope.from`;
- the request's roster hash, vault ak, threshold/max, sighash, intent hash, alpha and session id
  to match the locally inspected PCZT;
- `RequestStore` one-shot request/session and the 24 h payload TTL.

The request payload is encrypted with the room key (see `TRANSACTION-REVIEW.md` §1.5). The
relay sees the wrapper (`initiator`, `session_id`, ciphertext) and reject reasons/sizes/timing.

---

## 5. Status and residual risks

| Property | Source | Built artifact | Executed |
|---|---|---|---|
| Signed roster hellos / duplicate detection | yes | no (stale bindings/.so) | tests exist, not run |
| Bootstrap DKG (`dkgRunAuthenticatedBootstrap`) | yes | no | tests exist, not run |
| Roster adoption for legacy vaults | yes | no | tests exist, not run |
| Fingerprint display + manual confirmation | yes (`showRoster`) | no | JVM tests exist |
| Bootstrap auto-confirm | yes (weakens OOB check) | no | — |
| Relay duplicate-slot rejection | yes (same slot only) | — | test exists, not run |
| Relay TLS/auth/rate/expiry | **no** | — | — |
| PAKE / high-entropy room code | **no** (`len >= 8`) | — | — |
| One-person-two-slots prevention | **no** (social) | — | — |
| Roster local integrity/anchoring | **no** (plaintext JSON) | — | — |
| Identity seed protection | **no** (plaintext 0600) | — | — |

### Residual risks

1. **Trust-on-first-use slot allocation.** Whoever answers first with a valid identity gets the
   slot; the fingerprint comparison is the only defense. Auto-confirm after bootstrap bypasses
   it.
2. **Weak room passphrase.** The public room id is an offline verifier; `length >= 8` only. A
   cracked passphrase lets an attacker join a new ceremony.
3. **One person, multiple slots.** A device with several shares (or an attacker with several
   identities and the passphrase) can occupy several slots; the UI warns but does not prevent.
4. **Relay.** No TLS/auth/rate/expiry; the relay cannot read DKG `p2` or the request payload, but
   sees metadata and reject reasons; it can DoS.
5. **Identity key at rest.** Plaintext 0600 file, not Keystore-wrapped; theft = impersonation
   (not spending).
6. **Roster at rest.** Plaintext JSON, not signed/anchored; local tamper is limited by the share
   binding but not impossible.
7. **Deterministic ceremony ids.** Reusing the room passphrase/parameters can make old signed
   hellos replayable; use a fresh passphrase per ceremony or wipe state.
8. **No executed tests.** 84 Rust tests and 71 Android tests exist; none were run for this
   review.

---

## 6. What to fix next

1. Remove the bootstrap auto-confirm; require the out-of-band fingerprint confirmation.
2. Show a blocking warning during bootstrap if a slot's fingerprint was seen in an earlier
   ceremony with the same room/parameters.
3. Wrap the identity seed with the auth-bound Keystore key.
4. Add PAKE or a random ≥128-bit room code; stop using a human passphrase as the root secret.
5. Add relay TLS/auth/rate limits/expiry and a memory cap.
6. Add a strict "one device, one slot" warning (not just a post-hoc warning) and a
   share-import flow that refuses to put a second signing share on a device unless explicitly
   acknowledged.
7. Execute the existing tests and add instrumentation for the roster/fingerprint UI.
