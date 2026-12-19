# Security Fixes — Final Status Table

**Snapshot:** 2026-12-19 **22:15** (+05). This replaces the 21:38 version. The code changed
substantially: the review-first flow, encrypted requests, authenticated roster, request erase/
sweep and legacy-seal retirement are now **wired in source**. No build, tests, clippy, fmt or
git operation was run. The checked-in UniFFI bindings (20:19), `.so` (20:24) and APK (20:25)
**predate** the new Rust/Kotlin; the new flow is not in the demo APK until a rebuild.

**Status vocabulary**

- **Wired (source)** — the app calls it; not in the built artifact until rebuild.
- **Primitive** — code exists, but the app does not use it (or only tests/diagnostics do).
- **Absent** — no code.
- **Executed** — tests were run: **none** were run for this review.

---

## 1. Wired in source (implemented, not executed)

| ID | Finding | Before | After (source) | Evidence | Residual |
|---|---|---|---|---|---|
| F-01 | DKG `p2` plaintext to relay | verbatim | per-recipient ECDH+HKDF+XChaCha20, AAD room/from/to | `distributed.rs:270-350` | relay metadata; passphrase-held slot occupancy |
| F-02 | Relay substitutes peer key | plaintext keys | sealed under room key | `distributed.rs:225-266` | passphrase holder |
| F-03 | Nonce reuse | no guard | `Signer` one-shot + `sign_with_alpha_checked` | `uniffi_api.rs:416-486`; `signing_security.rs` | not executed |
| F-04 | Invalid share accepted | aggregate trusted | per-share verify + aggregate verify | `sign.rs:94-147` | remote attribution late |
| F-05 | Unverified final signature | returned | `verify_final` under `rk` | `distributed.rs:2071` etc. | — |
| F-06 | Wrong alpha/rk | no check | `rk == ak + alpha·G` | `pczt.rs:46-53` | — |
| F-07 | Bogus PCZT signature | no check | PCZT signer verifies | `wallet_api.rs:655-695` | — |
| F-08 | Plaintext backup | plaintext | Argon2id + XChaCha20; magic AAD | `wallet_api.rs:740-824` | weak user passphrase |
| F-09 | Wrong/tampered backup | accepted | AEAD failure | `wallet_api.rs:781-824` | share↔account not checked |
| F-10 | Non-consecutive participants | positional ids | explicit ids | `uniffi_api.rs:325-374` | — |
| F-11 | Dummy/foreign spends signed | all | filter `rk == ak + alpha·G` | `wallet_api.rs:608-624` | outputs not fully parsed |
| F-12 | Share over FFI | possible | opaque `Share`; AEAD export only | `uniffi_api.rs:84-135` | zeroization unverified |
| F-13 | Cloud/ADB backup | default | `allowBackup=false` | manifest | debug APK |
| F-14 | Mainnet accident | configurable | `Network::TestNetwork` | `wallet_api.rs:55` | no runtime guard |
| F-15 | Secrets in logs | possible | logging prefixes only | `MainActivity` | Diagnostics shows FVK |
| F-16 | Real proofs/extraction | mocks | Halo2 + official extractor | `route_d.rs` | not executed |
| **F-17** | **Blind signing (main path)** | signer got `(sighash, alpha)` only | `distributedSignStartPczt` sends the PCZT; `peek` inspects; `commit` re-checks the approved intent and package message; encrypted payload | `MainActivity.kt:3646`; `distributed.rs:1540, 1672, 1885`; `intent.rs:604` | legacy path has no user review; no executed test |
| **F-18** | **Review fail-open** | local signing continued when inspection failed | `inspectedProposalOrRefuse` is a hard gate for local + distributed | `MainActivity.kt:1654-1678, 1700, 3600` | no executed UI test |
| **F-19** | **Unencrypted request / PCZT to relay** | PCZT in clear in the payload | XChaCha20-Poly1305 under room key, AAD room+request id; plaintext requests refused | `distributed.rs:1322-1477`; `request_privacy.rs` | reject reasons/sizes/timing visible; legacy clear requests accepted |
| **F-20** | **PCZT retained after decision** | stored forever | erased on commit/reject; 24 h sweep; burn markers stay | `request_guard.rs:240-315` | plaintext until then; no tx expiry |
| **F-21** | **No participant identity / roster** | passphrase only | signed roster hellos + authenticated DKG (`dkgRunAuthenticatedBootstrap`) + adoption (`rosterAdopt`) + fingerprint UI | `distributed.rs:2209, 2345`; `roster_hello.rs`; `MainActivity.kt:2200, 2871, 2362` | trust-on-first-use; bootstrap auto-confirms; one person can hold two slots |
| **F-22** | **Keystore loss silent** | swallowed | `load` no decrypt; `KeystorePolicy` + UI; shares kept | `Store.kt`; `SecretAccess.kt`; `MainActivity.kt:3805-3838` | legacy fallback until retirement |
| **F-23** | **Auth gate absent** | no user auth | API 30+ auth-bound key + `BiometricPrompt`; legacy seal retired after a proven protected unlock | `AuthSealer.kt`; `BiometricGate.kt`; `MainActivity.kt:4000-4027` | conditional on API 30+ and retirement; API 24–29 app-level |
| **F-24** | **Default two shares on one device** | `keepCosigner=true` | default one share (`isChecked=false`); dev option DEV ONLY; warning if ≥ threshold | `MainActivity.kt:685-707, 1088-1094` | warned, not prevented |
| **F-25** | **Path traversal via participant id** | unsanitized filename | `requireSafeId` | `Store.kt:364-366` | slot still from JSON |
| **F-26** | **Request/session replay** | `seq` heuristic | persistent one-shot store; burn before share; restart-safe | `request_guard.rs`; `signing_security.rs` | no height expiry |
| **F-27** | **Legacy participant blind signing** | signed `(message, alpha)` | inspects PCZT, checks message/alpha/slot/package | `distributed.rs:767-859` | automated only, no user review; legacy initiator incompatible |

---

## 2. Primitive (not used by the app, or tests/diagnostics only)

| ID | Finding | State | Evidence | Why it is not a protection |
|---|---|---|---|---|
| P-01 | `dkg_run_authenticated` with an external signed invite | implemented | `distributed.rs:869-1160` | The app uses the bootstrap (self-signed invite), not a user-supplied invite; no invite UI/store. |
| P-02 | `seal_request_for_relay` / `open_request_from_relay` helpers | implemented | `distributed.rs:1485-1504` | Used by tests; the live path uses the same construction internally. |
| P-03 | `split_sign` trusted-dealer path | present | `split_sign.rs` | Not FFI-exposed; must never be exposed. |
| P-04 | Crash-safe nonce store | present | `nonces.rs` | Tests only; the app uses memory-only nonces. |
| P-05 | Legacy `distributed_sign_start` (no PCZT) | present | `distributed.rs:635-741` | Incompatible with the legacy signer; diagnostics only. |
| P-06 | Multiple same-alpha spends | implemented | `intent.rs:242-250` | The Android initiator refuses >1 (`SigningPreconditions`); core is broader. |
| P-07 | `roster_state`/`rosterAdopt` summaries | implemented | `distributed.rs:2345, 2552` | Wired in `showRoster`; subject to the artifact caveat. |

---

## 3. Absent

| ID | Finding | State | Where it must go | Residual |
|---|---|---|---|---|
| A-01 | PAKE / random ≥128-bit room code | absent | `distributed.rs:45-60`; UI | weak passphrase is an offline verifier |
| A-02 | Remove bootstrap auto-confirm; enforce OOB comparison | absent | `MainActivity.kt:2913-2919` | trust-on-first-use slot allocation |
| A-03 | One-person-two-slots prevention | absent (social) | roster/UI | attacker with passphrase can fill slots |
| A-04 | Identity seed Keystore wrapping | absent | `identity.rs`; `DeviceIdentity` | plaintext 0600 seed |
| A-05 | Wallet DB encryption | absent | `wallet.db` | viewing data at rest |
| A-06 | Atomic share writes | absent | `Store.saveShare` | truncated share on crash |
| A-07 | Share↔account binding on import | absent | `Store.importPackage` | mismatched backup imports |
| A-08 | Birth-day-correct restore / rescan | absent | `wallet_api.rs:229-261` | restored funded vault may show 0 |
| A-09 | Reshare / social recovery | absent | new ceremony | loss of shares is permanent |
| A-10 | Post-sign decoded intent re-check | absent | `showBroadcast` | broadcast screen uses UI values |
| A-11 | Change/padding classification for real PCZTs | unverified | `intent.rs:515` | may refuse/ misstate real sends |
| A-12 | Transaction expiry/height binding | absent | `SignRequest`/`RequestRecord` | only 24 h storage TTL |
| A-13 | Policy limits/allowlist | absent | new module | compromised initiator unhindered |
| A-14 | Relay TLS/auth/rate/expiry/memory cap | absent | `relay.rs` | DoS/metadata |
| A-15 | Full wipe | partial | `Store.forgetAll` | invoices/relay/rates remain |
| A-16 | StrongBox/attestation | absent | `AuthSealer` | software-only key possible |
| A-17 | Instrumentation / executed tests | absent | `androidTest`; run suites | unverified |
| A-18 | Independent audit / reproducible build | absent | process | unquantified risk |
| A-19 | Invoice reconciliation | heuristic | `MainActivity` invoice match | false "paid" |
| A-20 | Duplicate UFVK account guard | absent | `wallet_api.rs` | doubled balance |
| A-21 | Initiator-side failed request PCZT cleanup | absent (sweep only on signer peek) | `distributed.rs:1940-2080`; `request_guard.rs:285` | plaintext PCZT can remain after a timeout/reject |

---

## 4. Not executed (explicit)

- **No build.** The checked-in bindings/.so/APK are stale (20:19/20:24/20:25); the new FFI is not
  in the APK. `SecurityBridge` detects the missing symbols and refuses; the current demo APK
  cannot exercise the new flow.
- **No tests run.** 84 Rust tests and 71 Android JVM tests exist; none were executed for this
  review. The counts are from source (`#[test]`/`@Test`), not from a run.
- **No clippy/fmt/git.** No repository-changing operation was performed.
- On-device biometric behavior, StrongBox, device-credential + `CryptoObject`, real padded
  PCZTs, internal-scope change, multi-spend, relay memory/DoS and the full bootstrap/adopt flow
  were not executed.

---

## 5. Discrepancies that remain

| Claim | Reality (final source) |
|---|---|
| "The relay never sees the transaction." | True for the main request payload (encrypted). The relay still sees reject reasons, message sizes/timing, slots, session ids; a custom legacy clear request is accepted for compatibility. |
| "OS-enforced." | True only on API 30+ **and** after the legacy non-auth seal is retired. API 24–29 is app-level; before retirement the legacy copy can bypass the auth key. |
| "No single phone can move the money." | Removed from the welcome copy; a device with ≥ threshold shares still can, and the app warns rather than prevents. Default create now keeps one share. |
| "One spend per session." | The core allows several own spends with one shared alpha; the Android initiator refuses >1. The app is stricter, not the protocol. |
| "Authenticated DKG prevents slot occupancy." | It binds slots to identities and rejects duplicates, but slot allocation is trust-on-first-use/social; the bootstrap auto-confirms the roster; one person with two identities can hold two slots. |
| "Review-first signer works in the demo." | Wired in source, but the checked-in bindings/.so/APK are stale; no build was run. |
| "Legacy signer is blind." | It now inspects the PCZT and checks message/alpha/slot; it is still not a user review, and the legacy initiator sends no PCZT (incompatible). |
| "Identity seed is protected." | It is a plaintext 0600 file, not Keystore-wrapped. |
