package io.frostun.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IdentityDisplayTest {

    private val fingerprint =
        "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"

    @Test
    fun `short display groups the first 16 hex characters`() {
        assertEquals("A1B2-C3D4-E5F6-0718…", IdentityDisplay.short(fingerprint))
    }

    @Test
    fun `exact length fingerprint has no ellipsis`() {
        assertEquals("A1B2-C3D4-E5F6-0718", IdentityDisplay.short("a1b2c3d4e5f60718"))
    }

    @Test
    fun `blank fingerprint shows a placeholder`() {
        assertEquals(IdentityDisplay.UNAVAILABLE, IdentityDisplay.short(""))
        assertEquals(IdentityDisplay.UNAVAILABLE, IdentityDisplay.short("   "))
    }

    @Test
    fun `normalize strips separators and lowercases`() {
        assertEquals(
            "a1b2c3d4",
            IdentityDisplay.normalize(" A1B2-C3D4 "),
        )
        assertEquals("a1b2c3d4", IdentityDisplay.normalize("a1b2 c3d4"))
    }

    @Test
    fun `matches compares normalized values and rejects empty`() {
        assertTrue(IdentityDisplay.matches("A1B2-C3D4", "a1b2c3d4"))
        assertFalse(IdentityDisplay.matches("", ""))
        assertFalse(IdentityDisplay.matches("a1b2", "a1b3"))
    }

    @Test
    fun `custom grouping is honoured`() {
        assertEquals("A1B2C3D4-E5F60718", IdentityDisplay.short("a1b2c3d4e5f60718", groups = 2, groupSize = 8))
    }
}
