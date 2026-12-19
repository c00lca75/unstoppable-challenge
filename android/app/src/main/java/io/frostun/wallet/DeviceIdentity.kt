package io.frostun.wallet

/**
 * Per-install Ed25519 device identity.
 *
 * The Rust `IdentityHandle` is an opaque object: the private key is never
 * exported to Kotlin and never logged. The handle is cached in memory only and
 * is dropped when the process/activity ends.
 *
 * Creation order is fail-safe:
 * 1. `identityLoad(stateDir)` for an existing identity;
 * 2. `identityGenerateIn(stateDir)` on first use (the Rust side refuses to
 *    overwrite an existing identity);
 * 3. reload once if generation lost a race with another thread.
 */
object DeviceIdentity {
    data class Info(
        val fingerprint: String,
        val publicHex: String,
        val handle: Any,
    )

    private var cached: Info? = null

    fun current(): Info? = cached

    @Synchronized
    fun ensure(stateDir: String): Info {
        cached?.let { return it }
        if (!SecurityBridge.identityAvailable()) {
            throw SecurityBridge.FfiUnavailable(
                "Device identity requires regenerated UniFFI bindings " +
                    "(identityLoad / identityGenerateIn / identityFingerprint). " +
                    "Rebuild the app with the new Rust core.",
            )
        }

        val handle = try {
            SecurityBridge.identityLoad(stateDir)
        } catch (loadError: Throwable) {
            try {
                SecurityBridge.identityGenerateIn(stateDir)
            } catch (_: Throwable) {
                // Either another thread created the identity in between, or the
                // existing file is unreadable. Prefer a readable identity if it
                // now exists; otherwise surface the original load error.
                try {
                    SecurityBridge.identityLoad(stateDir)
                } catch (_: Throwable) {
                    throw loadError
                }
            }
        }

        val publicHex = SecurityBridge.identityPublicHex(handle)
        val fingerprint = SecurityBridge.identityFingerprint(handle)
        if (publicHex.isBlank() || fingerprint.isBlank()) {
            throw SecurityBridge.FfiUnavailable("The device identity could not be read.")
        }
        val info = Info(fingerprint = fingerprint, publicHex = publicHex, handle = handle)
        cached = info
        return info
    }

    /** Short fingerprint for screens; a clear placeholder when unavailable. */
    fun labelOrUnavailable(stateDir: String): String = try {
        "Device identity ${IdentityDisplay.short(ensure(stateDir).fingerprint)}"
    } catch (_: Throwable) {
        "Device identity unavailable — rebuild with the new Rust core"
    }

    /** Drops the cached handle; the persisted identity is never deleted here. */
    @Synchronized
    fun clearInMemory() {
        cached = null
    }
}
