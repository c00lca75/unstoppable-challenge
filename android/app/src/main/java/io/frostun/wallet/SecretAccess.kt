package io.frostun.wallet

/**
 * Normalized outcome of a Keystore / device-credential operation.
 * Kept free of Android types so the policy is unit-testable.
 */
enum class KeystoreStatus {
    OK,
    KEY_INVALIDATED,
    USER_NOT_AUTHENTICATED,
    LOCKED_OUT,
    NO_ENROLLMENT,
    NO_HARDWARE,
    KEY_MISSING,
    UNSUPPORTED,
    PERMANENT_ERROR,
    UNKNOWN,
}

enum class RecoveryAction {
    PROCEED,
    RETRY_AUTH,
    WAIT_AND_RETRY,
    REENROLL_BIOMETRIC,
    RESTORE_BACKUP,
    USE_LEGACY_SEAL,
    ABORT,
}

/**
 * Policy for Keystore failures.
 *
 * The invariant is: never delete a share because a key is unusable. If a
 * legacy (unauthenticated) sealed copy still exists we may fall back to it and
 * re-seal after a successful device auth; otherwise the user must restore a
 * participant backup.
 */
object KeystorePolicy {

    fun classify(error: Throwable?): KeystoreStatus {
        var current = error
        var depth = 0
        while (current != null && depth < 8) {
            val name = current.javaClass.simpleName
            val message = (current.message ?: "").lowercase()
            when {
                name == "KeyPermanentlyInvalidatedException" -> return KeystoreStatus.KEY_INVALIDATED
                name == "UserNotAuthenticatedException" -> return KeystoreStatus.USER_NOT_AUTHENTICATED
                name == "StrongBoxUnavailableException" -> return KeystoreStatus.UNSUPPORTED
                name == "UnrecoverableKeyException" -> return KeystoreStatus.KEY_MISSING
                name == "AEADBadTagException" || name == "BadPaddingException" ->
                    return KeystoreStatus.PERMANENT_ERROR
                name == "KeyStoreException" &&
                    (message.contains("not found") || message.contains("does not exist")) ->
                    return KeystoreStatus.KEY_MISSING
                name == "SecurityException" &&
                    (message.contains("not authenticated") || message.contains("user not auth")) ->
                    return KeystoreStatus.USER_NOT_AUTHENTICATED
                name == "IllegalStateException" &&
                    (message.contains("lockout") || message.contains("too many")) ->
                    return KeystoreStatus.LOCKED_OUT
                name == "IllegalStateException" &&
                    (message.contains("no longer available") || message.contains("invalidated")) ->
                    return KeystoreStatus.KEY_INVALIDATED
            }
            current = current.cause
            depth++
        }
        return if (error == null) KeystoreStatus.OK else KeystoreStatus.UNKNOWN
    }

    fun action(status: KeystoreStatus, legacySealAvailable: Boolean): RecoveryAction = when (status) {
        KeystoreStatus.OK -> RecoveryAction.PROCEED
        KeystoreStatus.USER_NOT_AUTHENTICATED -> RecoveryAction.RETRY_AUTH
        KeystoreStatus.LOCKED_OUT -> RecoveryAction.WAIT_AND_RETRY
        KeystoreStatus.NO_ENROLLMENT -> RecoveryAction.REENROLL_BIOMETRIC
        KeystoreStatus.KEY_INVALIDATED, KeystoreStatus.KEY_MISSING ->
            if (legacySealAvailable) RecoveryAction.USE_LEGACY_SEAL else RecoveryAction.RESTORE_BACKUP
        KeystoreStatus.NO_HARDWARE, KeystoreStatus.UNSUPPORTED ->
            if (legacySealAvailable) RecoveryAction.USE_LEGACY_SEAL else RecoveryAction.ABORT
        KeystoreStatus.PERMANENT_ERROR ->
            if (legacySealAvailable) RecoveryAction.USE_LEGACY_SEAL else RecoveryAction.RESTORE_BACKUP
        KeystoreStatus.UNKNOWN -> RecoveryAction.ABORT
    }

    fun message(status: KeystoreStatus): String = when (status) {
        KeystoreStatus.OK -> "Ready."
        KeystoreStatus.KEY_INVALIDATED ->
            "The device-protected vault key was invalidated (screen lock or biometrics changed). " +
                "Your shares were not deleted."
        KeystoreStatus.USER_NOT_AUTHENTICATED ->
            "Unlock the device and confirm it's you to use the vault share."
        KeystoreStatus.LOCKED_OUT ->
            "Too many attempts. Wait for the device lockout to expire, then retry. " +
                "A participant backup can always restore signing."
        KeystoreStatus.NO_ENROLLMENT ->
            "No biometrics or screen lock is enrolled. Set a screen lock in system settings."
        KeystoreStatus.NO_HARDWARE ->
            "This device does not expose biometric hardware; use the device screen lock."
        KeystoreStatus.KEY_MISSING ->
            "The protective key is missing from this device's Keystore. " +
                "Your shares are still on disk; restore a participant backup if the legacy copy is gone."
        KeystoreStatus.UNSUPPORTED ->
            "This device does not support the protected Keystore mode."
        KeystoreStatus.PERMANENT_ERROR ->
            "The protected vault key cannot decrypt the local copy. " +
                "Restore a participant backup; shares were not wiped."
        KeystoreStatus.UNKNOWN ->
            "The vault key could not be used. Nothing was deleted; restore a participant backup if this persists."
    }
}
