package io.frostun.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RolesTest {

    private val participants = listOf("01", "02", "03")

    @Test
    fun `legacy accounts get director accountant backup defaults`() {
        assertEquals(
            mapOf("01" to "director", "02" to "accountant", "03" to "backup"),
            Roles.defaultRoles(participants),
        )
        assertEquals(
            ParticipantRole.DIRECTOR,
            Roles.roleOf(participants, emptyMap(), "01"),
        )
        assertEquals(
            ParticipantRole.ACCOUNTANT,
            Roles.roleOf(participants, emptyMap(), "02"),
        )
        assertEquals(
            ParticipantRole.BACKUP,
            Roles.roleOf(participants, emptyMap(), "03"),
        )
    }

    @Test
    fun `stored roles override defaults and invalid values fall back`() {
        val stored = mapOf("01" to "auditor", "03" to "NONSENSE")
        assertEquals(ParticipantRole.AUDITOR, Roles.roleOf(participants, stored, "01"))
        assertEquals(ParticipantRole.BACKUP, Roles.roleOf(participants, stored, "03"))
    }

    @Test
    fun `stored roles for participants that are not in the vault are ignored`() {
        val stored = mapOf("99" to "auditor")
        val effective = Roles.effectiveRoles(participants, stored)
        assertFalse(effective.containsKey("99"))
        assertEquals(3, effective.size)
    }

    @Test
    fun `auditor cannot sign`() {
        val stored = mapOf("03" to "auditor")
        assertFalse(Roles.canSign(participants, stored, "03"))
        assertTrue(Roles.canSign(participants, stored, "01"))
    }

    @Test
    fun `signer ids exclude auditors and keep unknown local ids out of signing`() {
        val stored = mapOf("02" to "auditor")
        val local = listOf("01", "02", "03", "99")
        assertEquals(listOf("01", "03"), Roles.signerIds(participants, stored, local))
        assertEquals(listOf("02"), Roles.auditorIds(participants, stored, local))
    }

    @Test
    fun `withChange materializes defaults and updates one entry`() {
        val next = Roles.withChange(participants, emptyMap(), "02", ParticipantRole.AUDITOR)
        assertEquals("director", next["01"])
        assertEquals("auditor", next["02"])
        assertEquals("backup", next["03"])
    }

    @Test
    fun `withChange rejects unknown participant`() {
        assertThrows(IllegalArgumentException::class.java) {
            Roles.withChange(participants, emptyMap(), "07", ParticipantRole.BACKUP)
        }
    }

    @Test
    fun `policy warning appears when fewer signers than threshold remain`() {
        assertNull(Roles.policyWarning(participants, emptyMap(), 2))
        // Two auditors leave a single signer for a 2-of-3 policy.
        val stored = mapOf("02" to "auditor", "03" to "auditor")
        assertNotNull(Roles.policyWarning(participants, stored, 2))
        // One auditor still leaves two signers.
        assertNull(Roles.policyWarning(participants, mapOf("03" to "auditor"), 2))
    }

    @Test
    fun `role ids round-trip and labels exist`() {
        ParticipantRole.values().forEach { role ->
            assertEquals(role, ParticipantRole.fromId(role.id))
            assertFalse(role.defaultLabel.isBlank())
        }
        assertNull(ParticipantRole.fromId(""))
        assertNull(ParticipantRole.fromId(null))
    }

    @Test
    fun `disclaimer never claims cryptographic enforcement`() {
        assertTrue(Roles.DISCLAIMER.contains("application policy"))
        assertTrue(Roles.DISCLAIMER.contains("not implemented"))
    }
}
