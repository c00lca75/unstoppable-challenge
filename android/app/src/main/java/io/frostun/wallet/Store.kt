package io.frostun.wallet

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import uniffi.frost_core_prototype.Share
import uniffi.frost_core_prototype.shareExport
import uniffi.frost_core_prototype.shareImport
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Public account data. Never contains a spending key or a share. */
data class VaultAccount(
    val fvkHex: String,
    val unifiedAddress: String,
    val orchardAddressHex: String,
    val participants: List<String>,
    val threshold: Int,
    val birthday: Int,
    val server: String,
    val accountId: String,
    val imported: Boolean,
    val distributed: Boolean = false,
    val room: String = "",
    /**
     * Application-level role per participant id (`01` → `director`, …).
     * Empty for legacy accounts; [Roles.effectiveRoles] supplies defaults.
     * This is policy metadata only — it does not change what the shares can do.
     */
    val participantRoles: Map<String, String> = emptyMap(),
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("v", 2)
        put("fk", fvkHex)
        put("ua", unifiedAddress)
        put("addr", orchardAddressHex)
        put("parts", JSONArray(participants))
        put("threshold", threshold)
        put("birthday", birthday)
        put("server", server)
        put("account", accountId)
        put("imported", imported)
        put("distributed", distributed)
        put("room", room)
        put("roles", JSONObject(participantRoles))
    }

    companion object {
        fun fromJson(o: JSONObject) = VaultAccount(
            fvkHex = o.getString("fk"),
            unifiedAddress = o.getString("ua"),
            orchardAddressHex = o.getString("addr"),
            participants = o.getJSONArray("parts").let { a -> (0 until a.length()).map { a.getString(it) } },
            threshold = o.getInt("threshold"),
            birthday = o.optInt("birthday", 0),
            server = o.optString("server", DEFAULT_SERVER),
            accountId = o.optString("account", ""),
            imported = o.optBoolean("imported", false),
            distributed = o.optBoolean("distributed", false),
            room = o.optString("room", ""),
            participantRoles = o.optJSONObject("roles")?.let { roles ->
                roles.keys().asSequence().associateWith { key -> roles.optString(key, "") }
            } ?: emptyMap(),
        )
    }
}

/**
 * Legacy Keystore sealer: a random wrap secret sealed by a **non-authenticated**
 * AES-GCM Keystore key. Kept for existing vaults and for the documented API
 * 24–29 fallback. New vaults on API 30+ use [AuthSealer] instead.
 */
object KeystoreSealer {
    private const val ALIAS = "zkf_local_wrap_v1"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    fun seal(plain: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ct = cipher.doFinal(plain)
        val out = cipher.iv + ct
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    fun unseal(sealed: String): ByteArray {
        val raw = Base64.decode(sealed, Base64.NO_WRAP)
        val iv = raw.copyOfRange(0, 12)
        val ct = raw.copyOfRange(12, raw.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        return cipher.doFinal(ct)
    }
}

/**
 * Local persistence: public account JSON + shares sealed at rest.
 *
 * Secret handling rules:
 * - shares are **not** decrypted at app start; [unlockLegacy] /
 *   [unlockWithAuthCipher] must run after a successful device authentication,
 *   and [lockSecrets] drops the wrap secret from memory;
 * - the share blob is encrypted in Rust (Argon2id + XChaCha20-Poly1305) with a
 *   random per-install wrap secret;
 * - on API 30+ the wrap secret is sealed with an auth-bound Keystore key so the
 *   OS enforces the device authentication; API 24–29 (and migrated legacy
 *   vaults) use [KeystoreSealer] plus the app-level [BiometricGate];
 * - no share, seed or nonce is ever logged.
 */
class WalletStore(private val ctx: Context) {
    enum class SealMode { NONE, LEGACY, AUTH }

    private val prefs = ctx.getSharedPreferences("zkf_wallet", Context.MODE_PRIVATE)
    private val dir = File(ctx.filesDir, "wallet").apply { mkdirs() }
    private val accountFile = File(dir, "account.json")
    private val sharesDir = File(dir, "shares").apply { mkdirs() }
    private val auditLog = AuditLog(File(dir, "audit.log"))

    /** Wrap secret in RAM only while an authorized operation is running. */
    private var unlockedWrap: String? = null

    var account: VaultAccount? = null
        private set

    val dbPath: String get() = File(dir, "wallet.db").absolutePath

    /** Directory for Rust signer session state (`distributedSignPeek/Commit`). */
    val stateDir: String get() = dir.absolutePath

    fun hasWallet(): Boolean = accountFile.exists()

    // ---------- load / account ----------

    fun load() {
        account = null
        unlockedWrap = null
        if (!accountFile.exists()) return
        account = VaultAccount.fromJson(JSONObject(accountFile.readText()))
    }

    fun saveAccount(acc: VaultAccount) {
        account = acc
        accountFile.writeText(acc.toJson().toString(2))
    }

    // ---------- local shares (sealed at rest) ----------

    fun localShareIds(): List<String> =
        sharesDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".bin") }
            ?.map { it.nameWithoutExtension }
            ?.sorted()
            ?: emptyList()

    fun hasLocalShares(): Boolean = localShareIds().isNotEmpty()

    fun isUnlocked(): Boolean = unlockedWrap != null

    fun lockSecrets() {
        unlockedWrap = null
    }

    /** Persist a participant share sealed at rest. Requires an unlocked wrap secret. */
    fun saveShare(participantId: String, share: Share) {
        requireSafeId(participantId)
        val blob = shareExport(share, requireWrap())
        File(sharesDir, "$participantId.bin").writeText(Base64.encodeToString(blob, Base64.NO_WRAP))
    }

    /** Import one local share. Throws if the secrets are locked or the file is foreign. */
    fun shareFor(participantId: String): Share {
        requireSafeId(participantId)
        val file = File(sharesDir, "$participantId.bin")
        if (!file.exists()) throw IllegalStateException("No local share for participant $participantId")
        val blob = Base64.decode(file.readText(), Base64.NO_WRAP)
        return shareImport(blob, requireWrap())
    }

    fun <T> withShare(participantId: String, block: (Share) -> T): T = block(shareFor(participantId))

    /** Requires an authorized operation; see [unlockLegacy] / [unlockWithAuthCipher]. */
    fun localShares(): List<Share> = localShareIds().map { shareFor(it) }

    /** Participant slot → share, in sorted order. Requires unlocked secrets. */
    fun localEntries(): List<Pair<String, Share>> = localShareIds().map { it to shareFor(it) }

    // ---------- wrap secret: legacy + auth-bound modes ----------

    fun sealMode(): SealMode = when {
        prefs.contains(PREF_WRAP_AUTH) -> SealMode.AUTH
        prefs.contains(PREF_WRAP_LEGACY) -> SealMode.LEGACY
        else -> SealMode.NONE
    }

    /** True while the pre-auth sealed copy is still present (recovery path). */
    fun hasLegacySeal(): Boolean = prefs.contains(PREF_WRAP_LEGACY)

    /**
     * Deletes the retained non-auth sealed copy (best effort).
     *
     * Call only after the auth-bound key has been proven on this device by
     * decrypting at least one local share. Returns true when no legacy copy
     * remains; never touches share files.
     */
    fun removeLegacySealBestEffort(): Boolean = try {
        prefs.edit().remove(PREF_WRAP_LEGACY).commit()
        !prefs.contains(PREF_WRAP_LEGACY)
    } catch (_: Throwable) {
        false
    }

    fun markLegacySealRemoved() {
        prefs.edit().putBoolean(PREF_LEGACY_REMOVED, true).apply()
    }

    fun legacySealRemovalRecorded(): Boolean = prefs.getBoolean(PREF_LEGACY_REMOVED, false)

    /** IV of the auth-sealed wrap secret, or null. */
    fun authIv(): ByteArray? = try {
        prefs.getString(PREF_WRAP_AUTH, null)?.let { sealed ->
            val raw = Base64.decode(sealed, Base64.NO_WRAP)
            if (raw.size > 12) raw.copyOfRange(0, 12) else null
        }
    } catch (_: Throwable) {
        null
    }

    /** Open the auth-sealed wrap secret with a cipher unlocked by BiometricPrompt. */
    fun unlockWithAuthCipher(cipher: Cipher) {
        val sealed = prefs.getString(PREF_WRAP_AUTH, null)
            ?: throw IllegalStateException("No protected wrap secret is stored")
        unlockedWrap = String(AuthSealer.unseal(cipher, sealed), Charsets.UTF_8)
    }

    /**
     * Open the legacy (non-authenticated) sealed copy. Call only after an
     * app-level device authentication.
     */
    fun unlockLegacy() {
        val sealed = prefs.getString(PREF_WRAP_LEGACY, null)
            ?: throw IllegalStateException("No legacy wrap secret is stored")
        unlockedWrap = String(KeystoreSealer.unseal(sealed), Charsets.UTF_8)
    }

    /** Create the wrap secret for a brand-new vault, sealed by [cipher] (API 30+) or legacy. */
    fun adoptNewWrap(cipher: Cipher?) {
        val secret = newSecretHex()
        if (cipher != null) {
            prefs.edit()
                .putString(PREF_WRAP_AUTH, AuthSealer.seal(cipher, secret.toByteArray(Charsets.UTF_8)))
                .apply()
        } else {
            prefs.edit()
                .putString(PREF_WRAP_LEGACY, KeystoreSealer.seal(secret.toByteArray(Charsets.UTF_8)))
                .apply()
        }
        unlockedWrap = secret
    }

    /**
     * Re-seal the currently unlocked wrap secret with an auth-bound key.
     * The legacy sealed copy is intentionally kept for recovery; see the
     * migration notes in the report.
     */
    fun migrateToAuth(cipher: Cipher) {
        val secret = unlockedWrap ?: throw IllegalStateException("Unlock the vault before re-sealing")
        prefs.edit()
            .putString(PREF_WRAP_AUTH, AuthSealer.seal(cipher, secret.toByteArray(Charsets.UTF_8)))
            .apply()
    }

    // ---------- import / export ----------

    /** Portable backup: public account + passphrase-encrypted share. */
    fun exportPackage(participantId: String, passphrase: String): String {
        requireSafeId(participantId)
        if (!File(sharesDir, "$participantId.bin").exists()) {
            throw IllegalStateException("No local share for participant $participantId")
        }
        val share = shareFor(participantId)
        val acc = account ?: throw IllegalStateException("No wallet")
        val blob = shareExport(share, passphrase)
        return JSONObject().apply {
            put("v", 1)
            put("account", acc.toJson())
            put("participant", participantId)
            put("share", Base64.encodeToString(blob, Base64.NO_WRAP))
        }.toString(2)
    }

    /**
     * Import a portable backup into this device.
     *
     * [newWrapCipher] seals a fresh wrap secret when this device has none
     * (API 30+); pass null on API 24–29 / when a wrap already exists.
     */
    fun importPackage(json: String, passphrase: String, newWrapCipher: Cipher? = null) {
        val o = JSONObject(json)
        val acc = VaultAccount.fromJson(o.getJSONObject("account"))
        val existing = account
        if (existing != null && existing.fvkHex != acc.fvkHex) {
            throw IllegalStateException(
                "A different vault already exists on this device. Delete it in Settings first.",
            )
        }
        val participant = o.getString("participant")
        requireSafeId(participant)
        val blob = Base64.decode(o.getString("share"), Base64.NO_WRAP)
        // Throws on a wrong passphrase before anything is written.
        val share = shareImport(blob, passphrase)
        if (sealMode() == SealMode.NONE) adoptNewWrap(newWrapCipher)
        saveAccount(acc)
        saveShare(participant, share)
    }

    // ---------- audit log ----------

    fun appendAudit(actor: String, action: String, before: String, after: String): AuditRecord =
        auditLog.append(actor, action, before, after)

    fun auditRecords(): List<AuditRecord> = auditLog.read()

    fun auditValid(): Boolean = auditLog.verified()

    fun auditMalformed(): Boolean = auditLog.readWithStatus().second

    // ---------- destruction ----------

    fun forgetAll() {
        accountFile.delete()
        sharesDir.listFiles()?.forEach { it.delete() }
        account = null
        unlockedWrap = null
        File(dbPath).delete()
        File("$dbPath-wal").delete()
        File("$dbPath-shm").delete()
        auditLog.clear()
        val editor = prefs.edit().remove(PREF_WRAP_LEGACY).remove(PREF_WRAP_AUTH)
        prefs.all.keys
            .filter {
                it.startsWith("st_") ||
                    it == "pending_tx" ||
                    it == "signing_log" ||
                    it == "reseal_skipped" ||
                    it == "legacy_seal_removed"
            }
            .forEach { editor.remove(it) }
        editor.apply()
        try {
            AuthSealer.deleteKey()
        } catch (_: Throwable) {
            // Best effort; the sealed value above is already gone.
        }
    }

    // ---------- internals ----------

    private fun requireWrap(): String = unlockedWrap ?: throw IllegalStateException(
        "Vault shares are locked. Confirm it's you with the device lock first.",
    )

    private fun newSecretHex(): String {
        val fresh = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        return fresh.joinToString("") { "%02x".format(it) }
    }

    private fun requireSafeId(id: String) {
        require(id.matches(Regex("[0-9A-Za-z_-]{1,16}"))) { "Invalid participant id" }
    }

    companion object {
        private const val PREF_WRAP_LEGACY = "wrap"
        private const val PREF_WRAP_AUTH = "wrap2"
        private const val PREF_LEGACY_REMOVED = "legacy_seal_removed"
    }
}

const val DEFAULT_SERVER = "https://testnet.zec.rocks:443"
