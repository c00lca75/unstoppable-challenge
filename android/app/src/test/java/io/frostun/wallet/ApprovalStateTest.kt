package io.frostun.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalStateTest {

    private var now = 1_000_000L
    private val state = ApprovalState(ttlMillis = 5 * 60_000L, clock = { now })

    private val intent = "aa".repeat(32)
    private val recipient = "utest1recipient"
    private val amount = 150_000_000L
    private val fee = 10_000L

    @Test
    fun `exact approval consumes once`() {
        state.remember(intent, recipient, amount, fee)
        assertTrue(state.consume(intent, recipient, amount, fee))
        assertFalse(state.consume(intent, recipient, amount, fee))
        assertNull(state.current())
    }

    @Test
    fun `changed intent hash invalidates approval`() {
        state.remember(intent, recipient, amount, fee)
        assertFalse(state.consume("bb".repeat(32), recipient, amount, fee))
        assertNull(state.current())
    }

    @Test
    fun `changed recipient invalidates approval`() {
        state.remember(intent, recipient, amount, fee)
        assertFalse(state.consume(intent, "utest1attacker", amount, fee))
        assertNull(state.current())
    }

    @Test
    fun `changed amount invalidates approval`() {
        state.remember(intent, recipient, amount, fee)
        assertFalse(state.consume(intent, recipient, amount + 1, fee))
        assertNull(state.current())
    }

    @Test
    fun `changed fee invalidates approval`() {
        state.remember(intent, recipient, amount, fee)
        assertFalse(state.consume(intent, recipient, amount, fee + 1))
        assertNull(state.current())
    }

    @Test
    fun `approval expires after the ttl`() {
        state.remember(intent, recipient, amount, fee)
        now += ApprovalState.DEFAULT_TTL_MILLIS + 1
        assertNull(state.current())
        assertFalse(state.consume(intent, recipient, amount, fee))
    }

    @Test
    fun `clear drops a pending approval`() {
        state.remember(intent, recipient, amount, fee)
        state.clear()
        assertNull(state.current())
        assertFalse(state.consume(intent, recipient, amount, fee))
    }

    @Test
    fun `remember normalizes the intent hash`() {
        state.remember("AA".repeat(32), "  $recipient  ", amount, fee)
        val current = state.current()
        assertEquals(intent, current?.intentHashHex)
        assertEquals(recipient, current?.recipient)
    }
}
