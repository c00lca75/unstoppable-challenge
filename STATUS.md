# Status — 2026-12-19

This file records what is actually verified, what is partial, and what is only implemented in source. It is updated at the end of each work session.

Legend: **VERIFIED** — executed and observed; **PARTIAL** — built or partly exercised; **NOT VERIFIED** — source only; **NOT DONE** — absent.

## Builds and tests (executed today)

| Check | Result |
|---|---|
| `cargo build --features wallet` | VERIFIED — builds |
| `cargo test --features wallet` | VERIFIED — **84 passed, 0 failed** |
| UniFFI bindings regenerated from the built library | VERIFIED — new records/functions present |
| Native library for the emulator (`build_native.sh`, x86_64) | VERIFIED |
| Android `assembleDebug` | VERIFIED — APK produced |
| Android `testDebugUnitTest` | VERIFIED — **75 passed, 0 failed** |
| Relay built and listening on `0.0.0.0:9735` | VERIFIED |

### Defects found and fixed during validation

1. `intent.rs` summary format string had a missing placeholder (compile error) — fixed.
2. Two tests in `signing_security.rs` built a 2-of-3 signing package with one commitment, so the "mismatch refused" case could pass for the wrong reason. Both now build a valid two-commitment package; the mismatch and cross-session refusals are real.

## Security foundation (implemented, now compiling and tested)

| Item | Status |
|---|---|
| PCZT inspection: outputs, amounts, fee, memo, change, unknown outputs | VERIFIED by unit tests; real-wallet PCZT review is PARTIAL |
| Package message equals inspected sighash | VERIFIED by test |
| Request/session replay guard, burn before publishing a share | VERIFIED by tests |
| Request payload encrypted with the room key | VERIFIED by tests |
| Request-store erasure on commit/reject, 24 h sweep | VERIFIED by tests |
| Ed25519 device identity, envelopes, fingerprints | VERIFIED by tests |
| Roster bootstrap and adoption, duplicate-slot/identity refusal | VERIFIED by tests |
| Android review screen + Approve/Reject, single-use approval | VERIFIED by JVM tests |
| Auth-bound Keystore key and biometric/device-credential gate | PARTIAL — compiles; device run in progress |
| Legacy non-auth seal retirement after a proven protected unlock | PARTIAL — source only |
| Roles as application policy, auditor cannot sign | VERIFIED by JVM tests |

## Device validation (in progress)

| Step | Status |
|---|---|
| Two API 34 emulators booted, PIN set, APK installed | VERIFIED |
| Existing funded 2-of-3 vault found on the emulators (shares 01 and 02) | VERIFIED |
| Roster adoption on the existing vault | PARTIAL — started, not completed |
| Fresh bootstrap DKG on two devices | NOT VERIFIED in this session |
| Full send: invoice → PCZT → review → approve → threshold sign → broadcast → confirmation | NOT VERIFIED in this session (an earlier session broadcast and mined a testnet tx; it has not been repeated after the security changes) |

## Known gaps

- **Identity is not in the share backup.** Restoring a share on a new device creates a new identity that does not match the roster slot. A re-admission flow is designed but not implemented; migration of identities is intentionally not attempted.
- **Invoice status is a heuristic** (amount and height). No memo matching from the chain, no expiry, no reorg handling, no double-payment protection.
- **One vault per install**; no reshare/repair.
- **Roles are app-level.** Any M shares can sign; this is stated in the UI and docs.
- **No external audit**, no reproducible build.
- **Relay metadata** (room, slot, request id, size, timing, reject reasons) is visible to the relay.
- The legacy non-auth seal remains until the protected key has been proven on the device.

## Next steps

1. Complete roster adoption on the funded vault and run the full two-device testnet flow; record txid and confirmation height.
2. Exercise the review screen with real PCZTs: one spend, several spends, change, memo with and without OCK, Orchard and Ironwood, a deliberately unknown output.
3. Add identity to the backup package or implement a signed re-admission flow (after a separate security analysis).
4. Invoice reconciliation: memo from the chain, expiry, reorg, double-pay guard.
5. Independent audit before any mainnet consideration.
