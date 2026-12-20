package io.frostun.wallet

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import javax.crypto.Cipher

/**
 * Device-authentication gate.
 *
 * - Android 11+ (API 30): BIOMETRIC_WEAK | DEVICE_CREDENTIAL through
 *   [BiometricPrompt]; a CryptoObject can be attached so the Keystore key is
 *   unlocked only for this one operation. With a CryptoObject the prompt asks
 *   for BIOMETRIC_STRONG | DEVICE_CREDENTIAL, the same classes the sealing key
 *   accepts ([AuthSealer]); AndroidX refuses a CryptoObject with BIOMETRIC_WEAK
 *   ("Crypto-based authentication is not supported for Class 2 (Weak)
 *   biometrics"), which made every crypto-bound prompt fail on API 30+.
 * - Android 7–10 (API 24–29): BiometricPrompt supports biometrics only for
 *   crypto-bound keys and does not accept DEVICE_CREDENTIAL. The gate falls
 *   back to the system device-credential confirmation screen (Keyguard) for
 *   non-crypto operations, and the vault uses the legacy seal documented in
 *   [AuthSealer].
 *
 * This gate is always paired with an actual operation: callers run the
 * sensitive code only from `onAuthorized`. Nothing is "checked and ignored".
 */
object BiometricGate {
    private const val REQUEST_DEVICE_CREDENTIAL = 0x5A4B
    private var pendingCredential: ((Boolean) -> Unit)? = null
    private var promptActive = false

    enum class Availability {
        READY,
        DEVICE_CREDENTIAL_ONLY,
        NO_ENROLLMENT,
        NO_HARDWARE,
        TEMPORARILY_UNAVAILABLE,
        UNSUPPORTED,
        UNKNOWN,
    }

    /** [crypto]: the prompt unlocks a Keystore key, which needs a Class 3 (strong) biometric. */
    fun allowedAuthenticators(crypto: Boolean = false): Int =
        authenticatorsFor(Build.VERSION.SDK_INT, crypto)

    /** Pure for tests: which authenticator classes a prompt may offer. */
    fun authenticatorsFor(sdk: Int, crypto: Boolean): Int {
        val biometric = if (crypto) {
            BiometricManager.Authenticators.BIOMETRIC_STRONG
        } else {
            BiometricManager.Authenticators.BIOMETRIC_WEAK
        }
        return if (sdk >= Build.VERSION_CODES.R) {
            biometric or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        } else {
            biometric
        }
    }

    /** Clears transient prompt state after an activity recreation. */
    fun resetPromptState() {
        promptActive = false
        pendingCredential = null
    }

    fun availability(context: Context, crypto: Boolean = false): Availability {
        val manager = BiometricManager.from(context)
        val result = try {
            manager.canAuthenticate(allowedAuthenticators(crypto))
        } catch (_: Throwable) {
            return Availability.UNSUPPORTED
        }
        return when (result) {
            BiometricManager.BIOMETRIC_SUCCESS -> Availability.READY
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED ->
                if (isDeviceSecure(context)) Availability.DEVICE_CREDENTIAL_ONLY else Availability.NO_ENROLLMENT
            BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE ->
                if (isDeviceSecure(context)) Availability.DEVICE_CREDENTIAL_ONLY else Availability.NO_HARDWARE
            BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE -> Availability.TEMPORARILY_UNAVAILABLE
            BiometricManager.BIOMETRIC_ERROR_UNSUPPORTED,
            BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED -> Availability.UNSUPPORTED
            else -> Availability.UNKNOWN
        }
    }

    /**
     * Shows the system prompt. The sensitive action must be performed inside
     * [onAuthorized]; on any error/cancel [onFailure] is called instead and the
     * action must not run.
     */
    fun authenticate(
        activity: FragmentActivity,
        title: String,
        subtitle: String,
        cipher: Cipher?,
        onAuthorized: (Cipher?) -> Unit,
        onFailure: (String) -> Unit,
    ) {
        if (promptActive) {
            onFailure("Another authorization is already in progress.")
            return
        }
        val status = availability(activity, crypto = cipher != null)
        when {
            status == Availability.READY -> launch(activity, title, subtitle, cipher, onAuthorized, onFailure)

            // API 30+: the prompt itself offers the device credential.
            status == Availability.DEVICE_CREDENTIAL_ONLY && supportsDeviceCredentialInPrompt() ->
                launch(activity, title, subtitle, cipher, onAuthorized, onFailure)

            // API 24-29: no usable biometric for this operation. The system
            // credential screen is the only gate; it cannot unlock a Keystore
            // crypto key, so it is only offered for non-crypto operations.
            !supportsDeviceCredentialInPrompt() && isDeviceSecure(activity) && cipher == null ->
                requestDeviceCredential(activity, onAuthorized, onFailure)

            status == Availability.TEMPORARILY_UNAVAILABLE ->
                onFailure("Biometric hardware is temporarily unavailable. Try again in a moment.")

            status == Availability.NO_ENROLLMENT ->
                onFailure(KeystorePolicy.message(KeystoreStatus.NO_ENROLLMENT))

            status == Availability.NO_HARDWARE ->
                onFailure(KeystorePolicy.message(KeystoreStatus.NO_HARDWARE))

            status == Availability.DEVICE_CREDENTIAL_ONLY ->
                onFailure("This operation needs biometric authentication, but none is enrolled on this device.")

            status == Availability.UNKNOWN ->
                launch(activity, title, subtitle, cipher, onAuthorized, onFailure)

            else -> onFailure("This device cannot confirm the screen lock. Nothing was changed.")
        }
    }

    /** Must be called from the host activity's `onActivityResult`. */
    fun onActivityResult(requestCode: Int, resultCode: Int): Boolean {
        if (requestCode != REQUEST_DEVICE_CREDENTIAL) return false
        val callback = pendingCredential
        pendingCredential = null
        callback?.invoke(resultCode == Activity.RESULT_OK)
        return true
    }

    private fun launch(
        activity: FragmentActivity,
        title: String,
        subtitle: String,
        cipher: Cipher?,
        onAuthorized: (Cipher?) -> Unit,
        onFailure: (String) -> Unit,
    ) {
        val executor = ContextCompat.getMainExecutor(activity)
        val prompt = BiometricPrompt(
            activity,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    promptActive = false
                    onAuthorized(result.cryptoObject?.cipher ?: cipher)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    promptActive = false
                    when (errorCode) {
                        BiometricPrompt.ERROR_NEGATIVE_BUTTON,
                        BiometricPrompt.ERROR_NO_BIOMETRICS,
                        BiometricPrompt.ERROR_HW_NOT_PRESENT -> {
                            if (!supportsDeviceCredentialInPrompt()) {
                                requestDeviceCredential(activity, onAuthorized, onFailure)
                            } else {
                                onFailure(errorMessage(errorCode, errString))
                            }
                        }
                        else -> onFailure(errorMessage(errorCode, errString))
                    }
                }

                // A single non-matching attempt: keep the prompt open.
                override fun onAuthenticationFailed() = Unit
            },
        )

        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(allowedAuthenticators(crypto = cipher != null))
            .apply {
                if (!supportsDeviceCredentialInPrompt()) {
                    setNegativeButtonText("Use screen lock")
                }
            }
            .build()

        promptActive = true
        try {
            if (cipher != null) {
                prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
            } else {
                prompt.authenticate(info)
            }
        } catch (t: Throwable) {
            promptActive = false
            onFailure(t.message ?: "The system prompt could not be shown.")
        }
    }

    private fun requestDeviceCredential(
        activity: FragmentActivity,
        onAuthorized: (Cipher?) -> Unit,
        onFailure: (String) -> Unit,
    ) {
        val keyguard = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguard == null || !keyguard.isDeviceSecure) {
            onFailure("No screen lock is set. Set a PIN, pattern or password in system settings.")
            return
        }
        val intent = keyguard.createConfirmDeviceCredentialIntent(
            "Frost Wallet",
            "Confirm it's you to use the vault share",
        )
        if (intent == null) {
            onFailure("The device lock could not be requested.")
            return
        }
        pendingCredential = { ok ->
            if (ok) onAuthorized(null) else onFailure("The screen lock was not confirmed.")
        }
        try {
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, REQUEST_DEVICE_CREDENTIAL)
        } catch (t: Throwable) {
            pendingCredential = null
            onFailure(t.message ?: "The device lock could not be opened.")
        }
    }

    private fun supportsDeviceCredentialInPrompt(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    private fun isDeviceSecure(context: Context): Boolean = try {
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        keyguard?.isDeviceSecure == true
    } catch (_: Throwable) {
        false
    }

    private fun errorMessage(code: Int, fallback: CharSequence): String = when (code) {
        BiometricPrompt.ERROR_LOCKOUT ->
            "Too many attempts. Wait for the device lockout, or use your screen lock, then retry."
        BiometricPrompt.ERROR_LOCKOUT_PERMANENT ->
            "Biometric unlock is locked. Open the device settings, unlock with your PIN/pattern, then retry."
        BiometricPrompt.ERROR_USER_CANCELED, BiometricPrompt.ERROR_CANCELED ->
            "Authorization cancelled. Nothing was changed."
        BiometricPrompt.ERROR_HW_UNAVAILABLE ->
            "Biometric hardware is unavailable. Try again in a moment."
        BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL ->
            "No device credential is set. Set a screen lock in system settings."
        BiometricPrompt.ERROR_SECURITY_UPDATE_REQUIRED ->
            "The device needs a security update before biometrics can be used."
        else -> fallback.toString().ifBlank { "Authorization failed. Nothing was changed." }
    }
}
