package io.frostun.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AuditChainTest {

    private fun chain(): List<AuditRecord> {
        val first = AuditChain.append(
            emptyList(), "device", "vault_create", "-", "participants=01,02,03", 1_000L,
        )
        val second = AuditChain.append(
            listOf(first), "participant:01", "role_change", "02:accountant", "02:auditor", 2_000L,
        )
        val third = AuditChain.append(
            listOf(first, second), "participant:01", "role_change", "03:backup", "03:director", 3_000L,
        )
        return listOf(first, second, third)
    }

    @Test
    fun `append links records with increasing sequence numbers`() {
        val records = chain()
        assertEquals(listOf(1L, 2L, 3L), records.map { it.seq })
        assertEquals(AuditChain.GENESIS, records[0].prevHash)
        assertEquals(records[0].hash, records[1].prevHash)
        assertNull(AuditChain.verify(records))
    }

    @Test
    fun `hash is deterministic`() {
        val a = AuditChain.hashOf(1, 10, "a", "b", "c", "d", AuditChain.GENESIS)
        val b = AuditChain.hashOf(1, 10, "a", "b", "c", "d", AuditChain.GENESIS)
        assertEquals(a, b)
        assertEquals(64, a.length)
    }

    @Test
    fun `editing a middle record is detected`() {
        val records = chain().toMutableList()
        val tampered = records[1].copy(after = "02:director")
        records[1] = tampered
        assertEquals(1, AuditChain.verify(records))
    }

    @Test
    fun `removing a record is detected`() {
        val records = chain().toMutableList()
        records.removeAt(1)
        assertNotNull(AuditChain.verify(records))
    }

    @Test
    fun `reordering is detected`() {
        val records = chain().toMutableList()
        val swapped = records[1]
        records[1] = records[2]
        records[2] = swapped
        assertNotNull(AuditChain.verify(records))
    }

    @Test
    fun `empty chain verifies`() {
        assertNull(AuditChain.verify(emptyList()))
    }
}
