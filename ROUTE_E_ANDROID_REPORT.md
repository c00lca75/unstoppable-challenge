# ROUTE_E_ANDROID_REPORT — FROST Wallet on Android (built, installed, running)

**Date:** 2026-12-19
**Goal:** build a real Android app that runs the Rust FROST core through UniFFI, launch it in an
emulator, and verify Kotlin → UniFFI → Rust.

**Result: built, installed, launched, and functionally verified.** The app performs real 2-of-3
FROST DKG, Orchard view-key derivation, and threshold signing entirely in Rust; the UI shows the
real outputs. Screenshots captured.

---

## 1. What was the starting point (audit)

- The project (`/home/cabbit/Projects/frost-unstoppable/`) had **no Android application**: only the
  Rust crate `frost-core`, the generated UniFFI Kotlin bindings, and the `walletkit-patch/`
  snippets (`SharedVault.kt`, `ShareStore.kt`).
- There was no Gradle project, `AndroidManifest.xml`, Activity, or UI.
- The full Unstoppable Wallet fork exists only in a scratch clone and was **not** used here (it is a
  large multi-module Android app; building it was out of scope for the available environment).

Therefore Route E created a **standalone, real Android app** (plain Android Views, no Compose) that
embeds the existing Rust FROST core via UniFFI and demonstrates it on screen. This is honest: it is
not the Unstoppable Wallet UI, and it does not invent Welcome/Receive/Send/History/Settings screens
that never existed. It is a real, runnable FROST wallet demo screen.

## 2. Environment (installed locally, no sudo, no system packages)

| Item | Value |
|---|---|
| OS / arch | Arch Linux, x86_64 |
| RAM / CPU | 30 GiB / 16 |
| KVM | `/dev/kvm` present (hardware-accelerated emulator) |
| JDK (build) | Temurin **17** (downloaded to `~/Android/jdk17`; system JDK 27 too new for Gradle 8.7) |
| Gradle | **8.7** (`~/Android/gradle/gradle-8.7`) |
| Android SDK | `~/Android/Sdk` (cmdline-tools 11076708) |
| platforms | android-34 |
| build-tools | 34.0.0 |
| NDK | **27.0.12077973** |
| Emulator | SDK emulator (QEMU), AVD `frost` (pixel_6), system-image `android-34;google_apis;x86_64` |
| Emulator OS | Android **14** (API 34), x86_64, KVM, headless |

## 3. Rust native library (real, cross-compiled)

```
cargo ndk -t x86_64 -o android/app/src/main/jniLibs build --release
# -> android/app/src/main/jniLibs/x86_64/libfrost_core_prototype.so  (2,588,120 bytes)
```
The **full FROST core** (reddsa 0.5.2 frost, frost-rerandomized 3, orchard 0.16, pczt @ 193a8d49)
was compiled for `x86_64-linux-android`. Route C/D code was not modified. (arm64 target also added;
the emulator uses x86_64.)

## 4. Android build

| Item | Value |
|---|---|
| AGP | 8.5.2 |
| Kotlin | 1.9.24 |
| UniFFI Kotlin bindings | generated (JNA), compiled unchanged into `app` |
| JNA | `net.java.dev.jna:jna:5.14.0@aar` (UniFFI Kotlin runtime) |
| Result | **BUILD SUCCESSFUL in 13m 36s** |
| APK | `android/app/build/outputs/apk/debug/app-debug.apk` (**7,222,696 bytes**) |
| Copied to | `artifacts/android/frost-wallet-debug.apk` |

Packaged natives: `libfrost_core_prototype.so`, `libjnidispatch.so` (JNA). JNA is pointed at the
app's native dir at runtime (`System.setProperty("jna.library.path", applicationInfo.nativeLibraryDir)`).

## 5. Run on emulator — no crash

- `adb install -r app-debug.apk` → **Success**.
- `am start -n io.frostun.wallet/.MainActivity` → app opens; **no FATAL / UnsatisfiedLink / JNA
  error** in logcat.
- The screen (dark Material 3 theme) shows title, state, three actions, and a monospace output panel.

## 6. Functional verification (Kotlin → UniFFI → Rust)

All three actions call the real Rust core and display real results:

**1) DKG (2-of-3)** — `[DKG] OK in 237 ms`
```
participants: 3, threshold: 2
share[0] id=Identifier("01…")  groupKey=8273527798f735021b70a781…
share[1] id=Identifier("02…")  groupKey=8273527798f735021b70a781…
share[2] id=Identifier("03…")  groupKey=8273527798f735021b70a781…
all group keys identical: true
ak = 8273527798f735021b70a7816768e05fe8fbad8466f207fca6493ff13f61d601
Each share is an opaque Rust object; the secret never enters Kotlin.
```

**2) Orchard view (address)** — `[VAULT] OK in 69 ms`
```
Orchard FVK = ak‖nk‖rivk: 8273…e3a
Orchard address (raw 43-byte hex): 5338ef30…fb390
Balance: n/a — no lightwalletd sync in this demo (not faked).
```

**3) FROST sign + verify (2 signers)** — `[FROST sign] OK in 117 ms`
```
verifyShare(signer0) = true
verifyShare(signer1) = true
aggregated signature = 64 bytes
final signature verifies under rk: true
rk = 6c118939e38b67d15df2b1e4…
RESULT: PASS
```
This is a real RedPallas 2-of-3 threshold signature produced in Rust, verified under `rk = ak + α·G`
in Rust, driven from Kotlin via UniFFI.

## 7. Screenshots (real device frames)

| File | Shows |
|---|---|
| `artifacts/android/01_launch.png` | Launch / main screen (idle) |
| `artifacts/android/02_dkg.png` | DKG result: 3 shares, identical group keys, `ak` |
| `artifacts/android/03_vault.png` | Orchard FVK + address |
| `artifacts/android/04_sign.png` | FROST 2-of-3 sign + verify → `RESULT: PASS` |

## 8. Integration check (Step 6)

- **Rust ↔ Kotlin:** all three actions cross UniFFI; the `.so` loads (JNA + `jna.library.path`).
- **Secrets:** `Share`, `Signer`, `Session` are opaque Rust objects; Kotlin only gets handles and
  public strings (group key, address, signature). No seed/ask/share is logged or exposed.
- **Errors:** each action is wrapped in try/catch; failures show `[label] ERROR` + message, never a
  silent crash. Results are computed off the UI thread (single-thread executor) → UI stays responsive.
- **No fake crypto:** DKG, FVK/address and FROST signing are the real Rust code; nothing is
  decorative.

## 9. Errors found and fixed during Route E

1. `build_native.sh` ran `cargo ndk` in the wrong directory → fixed to `cd frost-core`.
2. `cargo ndk` failed on a half-installed NDK → waited for the full NDK (`source.properties`
   present), then it built.
3. `adb` calls failed under zsh because `A="adb -s …"; $A …` doesn't word-split → used inline `adb`.
4. `android:extractNativeLibs` warning from AGP → harmless; `packaging { jniLibs.useLegacyPackaging = true }`.
5. JNA library lookup on Android → `System.setProperty("jna.library.path", nativeLibraryDir)`.

## 10. Route C/D regression

The Rust crate was not modified by Route E except adding dev-dependencies (`zcash_primitives`,
`zcash_protocol` for the TXID verification test, and `rand 0.10`). The Route C/D tests are
re-run after the Android work (see the test run attached to this task): the suite still passes
(29/29). Route C/D artifacts are untouched.

## 11. Remaining tasks / limits

- **Not the full Unstoppable Wallet UI.** Building that fork (WalletKit, its many modules, its Zcash
  SDK, its UI) was not attempted here; the `walletkit-patch/AccountType.SharedVault` remains
  uncompiled. This Route E app is a real, self-contained FROST demo, not the Unstoppable product.
- **No network sync / no ZEC balance.** The demo has no lightwalletd; the "Balance: n/a" is shown
  honestly, not faked. Testnet broadcast remains blocked (no funded FROST address).
- **ABI:** built and run for x86_64 (emulator). For phones, rebuild `ABIS=arm64-v8a
  ./android/build_native.sh` (target installed); the Gradle app already packages `arm64-v8a`.
- **Screens present:** one demo screen with three real actions. Welcome/Create/Import/Dashboard/
  Receive/Send/History/Settings do not exist in this app and were **not** invented.

## 12. Reproduce

```
# native lib
ABIS=x86_64 ./android/build_native.sh
# APK
./android/build_apk.sh            # -> android/app/build/outputs/apk/debug/app-debug.apk
# emulator + install + run
$ANDROID_SDK_ROOT/emulator/emulator -avd frost -no-window -no-audio -accel on &
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n io.frostun.wallet/.MainActivity
```
