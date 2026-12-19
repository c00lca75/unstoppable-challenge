package io.horizontalsystems.walletkit.entities.sharedvault

/**
 * Secure storage interface for a participant's FROST share (and, when used,
 * round-1 nonce material — nonces must never be persisted in the clear).
 *
 * The whole point of FROST here is that a stolen *file* must not let an attacker
 * spend: production implementations must encrypt the share with a key held by the
 * Android Keystore (hardware-backed where available), e.g. AES-GCM with a
 * `KeyGenParameterSpec` key that requires user authentication for use.
 *
 * This interface is what the vault adapter talks to. No implementation here is
 * shipped as "secure"; see [InsecureLocalShareStore] for the test-only one.
 */
interface ShareStore {
    /** Load this participant's share, or null if absent. */
    fun load(vaultId: String, participantId: String): ByteArray?

    /** Persist (or replace) this participant's share. */
    fun save(vaultId: String, participantId: String, share: ByteArray)

    /** Delete this participant's share (vault close / wipe). */
    fun delete(vaultId: String, participantId: String)

    /** True if this device holds the share for the vault. */
    fun has(vaultId: String, participantId: String): Boolean =
        load(vaultId, participantId) != null
}

/**
 * TEST ONLY — stores the share in process memory, NOT encrypted and NOT persisted.
 *
 * Explicit warning: do NOT use outside local test runs. In-memory only, so it
 * does not survive process death and is never written to user storage. It exists
 * so the integration prototype can run without an Android Keystore implementation.
 */
class InsecureLocalShareStore : ShareStore {
    private val store = mutableMapOf<Pair<String, String>, ByteArray>()

    override fun load(vaultId: String, participantId: String): ByteArray? =
        store[vaultId to participantId]?.copyOf()

    override fun save(vaultId: String, participantId: String, share: ByteArray) {
        store[vaultId to participantId] = share.copyOf()
    }

    override fun delete(vaultId: String, participantId: String) {
        val previous = store.remove(vaultId to participantId)
        previous?.fill(0)
    }
}

/*
 * Production follow-up (NOT implemented in this task):
 *
 * class KeystoreShareStore(context: Context) : ShareStore {
 *   // 1. Generate/get an AES key in AndroidKeyStore (setUserAuthenticationRequired
 *   //    = true for spending; or at least StrongBox-backed).
 *   // 2. AES/GCM/NoPadding encrypt the serialized KeyPackage bytes; store IV + ct.
 *   // 3. On load, decrypt into a ByteArray that the Rust side consumes via UniFFI
 *   //    and is zeroized after import (the Rust `Share` object holds it opaquely).
 *   // 4. Never log the plaintext; never put it in a Bundle / Intent / SavedState.
 * }
 */
