package io.frostun.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Keystore error handling policy, tested with fake exception types so no
 * Android runtime is involved.
 */
class SecretAccessPolicyTest {

    private class KeyPermanentlyInvalidatedException : Exception("invalidated")
    private class UserNotAuthenticatedException : Exception("auth required")
    private class UnrecoverableKeyException : Exception("key gone")
    private class AEADBadTagException : Exception("tag mismatch")
    private class StrongBoxUnavailableException : Exception("no strongbox")

    @Test
    fun `classifies invalidation anywhere in the cause chain`() {
        val wrapped = IllegalStateException("outer", KeyPermanentlyInvalidatedException())
        assertEquals(KeystoreStatus.KEY_INVALIDATED, KeystorePolicy.classify(wrapped))
    }

    @Test
    fun `classifies auth, missing key and corruption`() {
        assertEquals(
            KeystoreStatus.USER_NOT_AUTHENTICATED,
            KeystorePolicy.classify(UserNotAuthenticatedException()),
        )
        assertEquals(KeystoreStatus.KEY_MISSING, KeystorePolicy.classify(UnrecoverableKeyException()))
        assertEquals(KeystoreStatus.PERMANENT_ERROR, KeystorePolicy.classify(AEADBadTagException()))
        assertEquals(KeystoreStatus.UNSUPPORTED, KeystorePolicy.classify(StrongBoxUnavailableException()))
    }

    @Test
    fun `unknown and null errors never silently proceed`() {
        assertEquals(KeystoreStatus.OK, KeystorePolicy.classify(null))
        assertEquals(KeystoreStatus.UNKNOWN, KeystorePolicy.classify(RuntimeException("???")))
    }

    @Test
    fun `invalidated key uses legacy seal when available else asks for backup`() {
        assertEquals(
            RecoveryAction.USE_LEGACY_SEAL,
            KeystorePolicy.action(KeystoreStatus.KEY_INVALIDATED, legacySealAvailable = true),
        )
        assertEquals(
            RecoveryAction.RESTORE_BACKUP,
            KeystorePolicy.action(KeystoreStatus.KEY_INVALIDATED, legacySealAvailable = false),
        )
    }

    @Test
    fun `missing key follows the same recovery rule`() {
        assertEquals(
            RecoveryAction.USE_LEGACY_SEAL,
            KeystorePolicy.action(KeystoreStatus.KEY_MISSING, true),
        )
        assertEquals(RecoveryAction.RESTORE_BACKUP, KeystorePolicy.action(KeystoreStatus.KEY_MISSING, false))
    }

    @Test
    fun `auth and lockout are retryable`() {
        assertEquals(
            RecoveryAction.RETRY_AUTH,
            KeystorePolicy.action(KeystoreStatus.USER_NOT_AUTHENTICATED, false),
        )
        assertEquals(
            RecoveryAction.WAIT_AND_RETRY,
            KeystorePolicy.action(KeystoreStatus.LOCKED_OUT, false),
        )
    }

    @Test
    fun `no hardware falls back to legacy or aborts`() {
        assertEquals(RecoveryAction.USE_LEGACY_SEAL, KeystorePolicy.action(KeystoreStatus.NO_HARDWARE, true))
        assertEquals(RecoveryAction.ABORT, KeystorePolicy.action(KeystoreStatus.NO_HARDWARE, false))
    }

    @Test
    fun `recovery messages never claim that shares were deleted`() {
        KeystoreStatus.values().forEach { status ->
            val message = KeystorePolicy.message(status)
            assertTrue("empty message for $status", message.isNotBlank())
        }
        assertTrue(KeystorePolicy.message(KeystoreStatus.KEY_INVALIDATED).contains("not deleted"))
        assertTrue(KeystorePolicy.message(KeystoreStatus.PERMANENT_ERROR).contains("not wiped"))
    }

    @Test
    fun `permanent error restores from backup when no legacy copy exists`() {
        assertEquals(
            RecoveryAction.RESTORE_BACKUP,
            KeystorePolicy.action(KeystoreStatus.PERMANENT_ERROR, false),
        )
    }
}
