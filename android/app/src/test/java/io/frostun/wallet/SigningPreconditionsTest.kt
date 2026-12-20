package io.frostun.wallet

import org.junit.Assert.assertTrue
import org.junit.Test

class SigningPreconditionsTest {

    private val hash = "aa".repeat(32)
    private val pczt = byteArrayOf(1, 2, 3)

    private fun roster(
        adopted: List<String> = listOf("01", "02"),
        missing: List<String> = listOf("03"),
        threshold: Int = 2,
        maxSigners: Int = 3,
    ) = RosterSummary(
        rosterHashHex = hash,
        threshold = threshold,
        maxSigners = maxSigners,
        slots = (1..maxSigners).map { slot ->
            val id = "%02d".format(slot)
            // This phone's identity ("ab") is bound to slot 01.
            RosterSlotView(id, if (slot == 1) "AB" else "c$slot", "pub$id", "vs$id")
        },
        adopted = adopted,
        missing = missing,
    )

    private fun refusedReason(check: InitiatorCheck): String {
        assertTrue("expected refusal, got $check", check is InitiatorCheck.Refused)
        return (check as InitiatorCheck.Refused).reason
    }

    @Test
    fun `initiator refuses when the bridge is unavailable`() {
        val reason = refusedReason(
            SigningPreconditions.initiator(
                pczt = pczt,
                spends = 1,
                bridgeAvailable = false,
                identityFingerprint = "ab",
                roster = roster(),
                ownSlot = "01",
                confirmedRosterHash = hash,
            ),
        )
        assertTrue(reason.contains("bindings"))
        assertTrue(reason.contains("Nothing was signed"))
    }

    @Test
    fun `initiator refuses without a roster`() {
        val reason = refusedReason(
            SigningPreconditions.initiator(
                pczt = pczt,
                spends = 1,
                bridgeAvailable = true,
                identityFingerprint = "ab",
                roster = null,
                ownSlot = "01",
                confirmedRosterHash = null,
            ),
        )
        assertTrue(reason.contains("no roster"))
    }

    @Test
    fun `quorum with an offline slot is accepted`() {
        // 2-of-3, the third device has not adopted / is offline.
        val check = SigningPreconditions.initiator(
            pczt = pczt,
            spends = 1,
            bridgeAvailable = true,
            identityFingerprint = "ab",
            roster = roster(adopted = listOf("01", "02"), missing = listOf("03")),
            ownSlot = "01",
            confirmedRosterHash = hash,
        )
        assertTrue(check is InitiatorCheck.Ready)
    }

    @Test
    fun `below quorum is refused with counts and the missing action`() {
        val reason = refusedReason(
            SigningPreconditions.initiator(
                pczt = pczt,
                spends = 1,
                bridgeAvailable = true,
                identityFingerprint = "ab",
                roster = roster(adopted = listOf("01"), missing = listOf("02", "03")),
                ownSlot = "01",
                confirmedRosterHash = hash,
            ),
        )
        assertTrue(reason.contains("Only 1 of 3"))
        assertTrue(reason.contains("threshold is 2"))
        assertTrue(reason.contains("02, 03"))
        assertTrue(reason.contains("Secure this vault with device identities"))
    }

    @Test
    fun `own slot must have adopted the roster`() {
        val reason = refusedReason(
            SigningPreconditions.initiator(
                pczt = pczt,
                spends = 1,
                bridgeAvailable = true,
                identityFingerprint = "ab",
                roster = roster(adopted = listOf("02"), missing = listOf("01", "03")),
                ownSlot = "01",
                confirmedRosterHash = hash,
            ),
        )
        assertTrue(reason.contains("has not adopted"))
        assertTrue(reason.contains("slot 01"))
    }

    @Test
    fun `own slot must exist in the roster`() {
        val reason = refusedReason(
            SigningPreconditions.initiator(
                pczt = pczt,
                spends = 1,
                bridgeAvailable = true,
                identityFingerprint = "ab",
                roster = roster(),
                ownSlot = "09",
                confirmedRosterHash = hash,
            ),
        )
        assertTrue(reason.contains("not part of the vault roster"))
    }

    @Test
    fun `multi-spend is accepted at the precondition level`() {
        // Same-alpha enforcement is cryptographic and lives in Rust
        // (`single_own_spend_alpha`); a differing alpha surfaces as a core error.
        val check = SigningPreconditions.initiator(
            pczt = pczt,
            spends = 4,
            bridgeAvailable = true,
            identityFingerprint = "ab",
            roster = roster(),
            ownSlot = "01",
            confirmedRosterHash = hash,
        )
        assertTrue(check is InitiatorCheck.Ready)
    }

    @Test
    fun `zero spends and empty pczt are refused`() {
        assertTrue(
            refusedReason(
                SigningPreconditions.initiator(pczt, 0, true, "ab", roster(), "01", hash),
            ).contains("no shielded spend"),
        )
        assertTrue(
            refusedReason(
                SigningPreconditions.initiator(ByteArray(0), 1, true, "ab", roster(), "01", hash),
            ).contains("no PCZT"),
        )
    }

    @Test
    fun `initiator refuses without a device identity`() {
        val reason = refusedReason(
            SigningPreconditions.initiator(pczt, 1, true, null, roster(), "01", hash),
        )
        assertTrue(reason.contains("device identity"))
    }

    @Test
    fun `initiator refuses without out-of-band confirmation`() {
        val reason = refusedReason(
            SigningPreconditions.initiator(pczt, 1, true, "ab", roster(), "01", null),
        )
        assertTrue(reason.contains("Compare the roster fingerprints"))
    }

    @Test
    fun `initiator refuses a confirmation for a different roster`() {
        val reason = refusedReason(
            SigningPreconditions.initiator(
                pczt, 1, true, "ab", roster(), "01", "bb".repeat(32),
            ),
        )
        assertTrue(reason.contains("Compare the roster fingerprints"))
    }

    @Test
    fun `threshold below two is refused`() {
        val reason = refusedReason(
            SigningPreconditions.initiator(
                pczt = pczt,
                spends = 1,
                bridgeAvailable = true,
                identityFingerprint = "ab",
                roster = roster(adopted = listOf("01"), missing = emptyList(), threshold = 1, maxSigners = 3),
                ownSlot = "01",
                confirmedRosterHash = hash,
            ),
        )
        assertTrue(reason.contains("requires at least 2"))
    }

    @Test
    fun `a roster that is only read, with no adopted list, is enough`() {
        // `rosterState` returns `adopted: []`; slots bound in the roster count.
        val check = SigningPreconditions.initiator(
            pczt, 1, true, "ab", roster(adopted = emptyList(), missing = emptyList()), "01", hash,
        )
        assertTrue("got $check", check is InitiatorCheck.Ready)
    }

    @Test
    fun `own slot bound to another identity is refused`() {
        val reason = refusedReason(
            SigningPreconditions.initiator(
                pczt, 1, true, "cd", roster(adopted = emptyList(), missing = emptyList()), "01", hash,
            ),
        )
        assertTrue(reason.contains("another device identity"))
    }
}
