package io.frostun.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RosterTest {

    private val json = """
        {
          "rosterHashHex": "aabbccddeeff00112233445566778899aabbccddeeff00112233445566778899",
          "threshold": 2,
          "maxSigners": 3,
          "slots": [
            {"slot": 1, "fingerprint": "1111111111111111", "identityPubHex": "aa", "verifyingShareHex": "01"},
            {"slot": "2", "fingerprint": "2222222222222222", "identityPubHex": "bb", "verifyingShareHex": "02"},
            {"slot": 3, "fingerprint": "3333333333333333", "identityPubHex": "cc", "verifyingShareHex": "03"}
          ],
          "adopted": [1],
          "missing": [2, 3]
        }
    """.trimIndent()

    @Test
    fun `parses the roster summary returned by rosterAdopt and rosterState`() {
        val summary = RosterSummary.parse(json)
        assertNotNull(summary)
        val roster = summary!!
        assertEquals(2, roster.threshold)
        assertEquals(3, roster.maxSigners)
        assertEquals(3, roster.slots.size)
        assertEquals("01", roster.slots[0].slot)
        assertEquals("02", roster.slots[1].slot)
        assertEquals("1111111111111111", roster.slots[0].fingerprint)
        assertEquals(listOf("01"), roster.adopted)
        assertEquals(listOf("02", "03"), roster.missing)
        assertFalse(roster.complete)
    }

    @Test
    fun `missing message names the waiting slots`() {
        val summary = RosterSummary.parse(json)!!
        val message = summary.missingMessage()
        assertNotNull(message)
        val text = message!!
        assertTrue(text.contains("02, 03"))
        assertTrue(text.contains("Secure this vault with device identities"))
    }

    @Test
    fun `complete roster has no missing message`() {
        val complete = RosterSummary.parse(
            json.replace("\"missing\": [2, 3]", "\"missing\": []"),
        )!!
        assertTrue(complete.complete)
        assertNull(complete.missingMessage())
    }

    @Test
    fun `snake_case field aliases are accepted`() {
        val snake = """
            {"roster_hash_hex": "deadbeef", "threshold": 2, "max_signers": 4,
             "slots": [{"slot": "01", "identity_pub_hex": "aa", "verifying_share_hex": "bb"}],
             "adopted": [1], "missing": []}
        """.trimIndent()
        val summary = RosterSummary.parse(snake)!!
        assertEquals("deadbeef", summary.rosterHashHex)
        assertEquals(4, summary.maxSigners)
        assertEquals("aa", summary.slots[0].identityPubHex)
        assertEquals("bb", summary.slots[0].verifyingShareHex)
    }

    @Test
    fun `blank and malformed input yields null`() {
        assertNull(RosterSummary.parse(""))
        assertNull(RosterSummary.parse("   "))
        assertNull(RosterSummary.parse("not json"))
        assertNull(RosterSummary.parse("""{"threshold": 2}"""))
        assertNull(RosterSummary.parse("""{"rosterHashHex": ""}"""))
    }

    @Test
    fun `slot labels normalize numbers and padded strings`() {
        assertEquals("01", RosterSummary.normalizeSlot(1L))
        assertEquals("02", RosterSummary.normalizeSlot("2"))
        assertEquals("02", RosterSummary.normalizeSlot("02"))
        assertEquals("", RosterSummary.normalizeSlot(null))
    }

    @Test
    fun `slotFor normalizes both sides`() {
        val summary = RosterSummary.parse(json)!!
        assertNotNull(summary.slotFor("2"))
        assertEquals("02", summary.slotFor("02")?.slot)
    }
}
