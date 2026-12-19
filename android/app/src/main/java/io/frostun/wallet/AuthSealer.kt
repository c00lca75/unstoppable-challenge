package io.frostun.wallet

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keystore key that requires a device authentication **per use**
 * (`setUserAuthenticationRequired` + `setUserAuthenticationParameters(0, …)`).
 *
 * The wrap secret (which decrypts every share blob) is sealed with this key, so
 * the OS — not only the UI — refuses to release it without biometrics or the
 * device credential.
 *
 * Limitations, documented on purpose:
 * - `setUserAuthenticationParameters` exists from API 30. On API 24–29 the app
 *   falls back to [KeystoreSealer] plus the app-level [BiometricGate]; the
 *   shares are never re-encrypted silently.
 * - Keystore only accepts `AUTH_BIOMETRIC_STRONG` for crypto-bound keys; devices
 *   with weak-only biometrics use the device credential (allowed here) instead.
 * - `setInvalidatedByBiometricEnrollment(false)` is set because the device
 *   credential is also allowed; adding a fingerprint must not brick the vault.
 *   If the OS still reports invalidation, [KeystorePolicy] handles it and the
 *   legacy sealed copy (kept for recovery) is offered before any restore.
 */
object AuthSealer {
    const val ALIAS: String = "zkf_local_wrap_auth_v1"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val GCM_TAG_BITS = 128

    /** True when the OS can enforce per-use auth on a Keystore key. */
    fun supported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    fun keyExists(): Boolean = try {
        load().containsAlias(ALIAS)
    } catch (_: Throwable) {
        false
    }

    @android.annotation.SuppressLint("NewApi")
    fun ensureKey(): SecretKey {
        if (!supported()) {
            throw UnsupportedOperationException(
                "Protected Keystore mode requires Android 11 (API 30) or newer.",
            )
        }
        val ks = load()
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE,
        )
        val spec = KeyGenParameterSpec.Builder(
            ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setUserAuthenticationParameters(
                0,
                KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
            )
            .setInvalidatedByBiometricEnrollment(false)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    /**
     * Cipher for sealing a new secret. Pass it to BiometricPrompt as a
     * [androidx.biometric.BiometricPrompt.CryptoObject]; call [seal] only after
     * a successful authentication.
     */
    @android.annotation.SuppressLint("NewApi")
    fun encryptCipher(): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, ensureKey())
        }

    /** Cipher for opening an existing sealed value (IV comes from the payload). */
    @android.annotation.SuppressLint("NewApi")
    fun decryptCipher(iv: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(
                Cipher.DECRYPT_MODE,
                existingKey(),
                GCMParameterSpec(GCM_TAG_BITS, iv),
            )
        }

    /**
     * Never creates a replacement key on the decrypt path: a missing key must
     * surface as an error so the recovery policy can run instead of silently
     * producing a new key that can never open the stored ciphertext.
     */
    @android.annotation.SuppressLint("NewApi")
    private fun existingKey(): SecretKey {
        if (!supported()) {
            throw UnsupportedOperationException("Protected Keystore mode is unavailable.")
        }
        val entry = load().getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry
            ?: throw java.security.UnrecoverableKeyException(
                "Protected Keystore key is missing on this device",
            )
        return entry.secretKey
    }

    /** Returns `base64(iv ‖ ciphertext+tag)`. */
    fun seal(cipher: Cipher, plain: ByteArray): String {
        val ciphertext = cipher.doFinal(plain)
        val packed = cipher.iv + ciphertext
        return Base64.encodeToString(packed, Base64.NO_WRAP)
    }

    fun unseal(cipher: Cipher, sealed: String): ByteArray {
        val raw = Base64.decode(sealed, Base64.NO_WRAP)
        require(raw.size > 12) { "Sealed value is truncated" }
        return cipher.doFinal(raw.copyOfRange(12, raw.size))
    }

    fun deleteKey() {
        val ks = load()
        if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS)
    }

    private fun load(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
}
