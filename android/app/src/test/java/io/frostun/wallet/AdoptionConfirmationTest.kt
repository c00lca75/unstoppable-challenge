package io.frostun.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdoptionConfirmationTest {

    private val hash = "aa".repeat(32)
    private val other = "bb".repeat(32)

    @Test
    fun `confirmation requires the armed roster hash`() {
        val state = AdoptionConfirmation()
        assertFalse(state.confirm(hash))
        state.begin(hash)
        assertTrue(state.confirm(hash))
        assertTrue(state.isConfirmed(hash))
        assertNull(state.pendingHash())
    }

    @Test
    fun `a different roster cannot be confirmed while another is armed`() {
        val state = AdoptionConfirmation()
        state.begin(hash)
        assertFalse(state.confirm(other))
        assertFalse(state.isConfirmed(other))
        assertEquals(hash, state.pendingHash())
    }

    @Test
    fun `back navigation drops the pending confirmation`() {
        val state = AdoptionConfirmation()
        state.begin(hash)
        state.cancelPending()
        assertNull(state.pendingHash())
        assertFalse(state.confirm(hash))
        assertFalse(state.isConfirmed(hash))
    }

    @Test
    fun `reset clears a confirmed roster`() {
        val state = AdoptionConfirmation()
        state.begin(hash)
        assertTrue(state.confirm(hash))
        state.reset()
        assertFalse(state.isConfirmed(hash))
        assertNull(state.confirmedHash())
    }

    @Test
    fun `a new instance has no confirmation after restart`() {
        val first = AdoptionConfirmation()
        first.begin(hash)
        assertTrue(first.confirm(hash))
        assertTrue(first.isConfirmed(hash))

        val afterRestart = AdoptionConfirmation()
        assertFalse(afterRestart.isConfirmed(hash))
        assertNull(afterRestart.confirmedHash())
    }
}
