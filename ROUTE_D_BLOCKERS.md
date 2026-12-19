# ROUTE_D_BLOCKERS — What blocks the remaining steps

Route D reached **valid Orchard transaction offline** (real proofs + official extraction).
The only unmet parts of the GO criterion are the final external steps. None is a code gap in
the FROST/proof/extraction path; each is an environment/funding/hardware limit.

## B1. Testnet broadcast + confirmation — BLOCKED (funding + node)

**Why blocked:** a broadcast transaction must spend a note at an address whose spending authority
is the FROST group (`ak` from DKG/split + shared `nk`/`rivk`). This environment has:
- no Testnet wallet funded with TAZ at a FROST-owned address;
- no faucet budget/keys, and no instruction to obtain funds;
- no Zcash node/lightwalletd wired for submission from this harness.

A lightwalletd endpoint is reachable (`testnet.zec.rocks:443`), but reachability does not create a
note, and broadcasting requires a funded, FROST-controlled input.

**Procedure to unblock (Route B):**
1. Create the FROST vault (DKG or split), derive its Orchard address/FVK; verify the address
   belongs to the group (parse the FVK, check `address_at(0)`; a note sent there is spendable only
   by a threshold).
2. Fund it: request TAZ to that address (faucet `https://faucet.testnet.valargroup.dev` or an
   operator-provided Testnet account).
3. Build a real PCZT for that note (as in Route C/D) at a **NU6.3+** branch so the secure
   `PostNu6_3` circuit is used.
4. `split_sign::split_and_sign_pczt` (2-of-3) → `route_d::prove_and_extract` → tx bytes + txid.
5. Broadcast via a supported node/lightwalletd (e.g. `zcash-devtool pczt send`, or a
   `lightwalletd` + `SendTransaction`).
6. Wait for the block; confirm the txid is mined and the Orchard bundle verifies on-chain.

**Do not fabricate a txid or a confirmation.** Until step 6 runs, Route D's Go criterion is
**NO-GO**.

## B2. Android WalletKit build — BLOCKED (toolchain)

`gradle` absent, `ANDROID_HOME`/`ANDROID_SDK_ROOT` empty, no NDK. The Stage B Kotlin
(`walletkit-patch/.../sharedvault/`) and the UniFFI bindings cannot be compiled or run here.

**Required toolchain (exact):**
- JDK 17+ (present: `java`), Android SDK (platform 37, build-tools 37.0.0), NDK (r27+),
  Gradle 8.x.
- Rust Android targets: `rustup target add aarch64-linux-android`, `cargo-ndk`, build the
  `frost-core` **cdylib** for `arm64-v8a` (the SDK's Zcash native libs are ARM-only).
- Then: place `libfrost_core_prototype.so` in `jniLibs/arm64-v8a/`, add the generated Kotlin
  bindings, and run on an ARM device/emulator.

## B3. Circuit/branch (quality, not a hard block)

The current test PCZT is v5 at NU5 → `InsecurePreNu6_2` (historical circuit). Proofs/extraction
are consistent, but a production tx should be built at NU6.3+ → `PostNu6_3`. This is a harness
configuration change (initial chain state at NU6.3), not a FROST/proof code change.

## B4. ZIP-312 conformance (design note)

The FROST randomizer is the **PCZT-bound `alpha`**, not ZIP-312 `randomizer_generate(msg,
commitment_list)`. Cryptographically sound and PCZT-verified, but not literal ZIP-312. See
`FROST_CORE_IMPLEMENTATION.md` §2 and `FROST_WALLETKIT_INTEGRATION.md` §8.

## What is genuinely done (not blocked)

- Real Orchard Halo2 proofs for both spends: **done** (executed, `InsecurePreNu6_2`).
- Official PCZT extraction into a valid transaction: **done** (`pczt::roles::tx_extractor`).
- Local transaction validation (bundle verify): **done** (extractor verified proofs+signatures).
- 28/28 tests pass; Route C's 21 preserved.
