package dev.alessandrojcm.journal.memory

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LedgerAuditTest {
    private fun ledgerOf(vararg charges: Pair<String, Int>): List<Charge> {
        val ledger = Ledger()
        charges.forEachIndexed { index, (customer, cents) -> val _ = ledger.charge("key-$index", customer, cents) }
        return ledger.charges
    }

    @Test
    fun `every invoice charged once is correct`() {
        val audit = LedgerAudit(ledgerOf(*INVOICES.toTypedArray()))

        assertTrue(audit.chargedExactlyOnce)
        assertEquals("ledger: 5 charges for 5 invoices", audit.describe())
    }

    @Test
    fun `the order of the charges doesn't matter`() {
        assertTrue(LedgerAudit(ledgerOf(*INVOICES.reversed().toTypedArray())).chargedExactlyOnce)
    }

    @Test
    fun `a customer charged twice is wrong`() {
        val audit = LedgerAudit(ledgerOf(*INVOICES.toTypedArray(), "grace" to 800))

        assertFalse(audit.chargedExactlyOnce)
        assertEquals(mapOf("grace" to 2), audit.chargedMoreThanOnce)
        assertEquals("ledger: 6 charges for 5 invoices; charged more than once: grace x2", audit.describe())
    }

    @Test
    fun `a missed invoice or a wrong amount is wrong`() {
        val audit = LedgerAudit(ledgerOf("ada" to 1200, "grace" to 800, "alan" to 1500, "edsger" to 30))

        assertFalse(audit.chargedExactlyOnce)
        assertEquals(listOf("barbara"), audit.missed)
        assertEquals(
            "ledger: 4 charges for 5 invoices; not charged: barbara; unexpected: edsger 30",
            audit.describe(),
        )
    }
}
