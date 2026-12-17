package io.horizontalsystems.walletkit.modules.zcashinvoice

import io.horizontalsystems.walletkit.core.adapters.zcash.Zip321
import io.horizontalsystems.walletkit.core.adapters.zcash.Zip321Memo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.security.SecureRandom

class ZcashInvoicesTest {
    private val ua = "utest1zkkkjfxkamagznjr6ayemffj2d2gacdwpzcyw669pvg06xevzqslpmm27zjsctlkstl2vsw62xrjktmzqcu4yu9zdhdxqz3kafa4j2q85y6mv74rax0mew4x56y6xu9j5x3uxkr3g7y"
    private val invoice = ZcashInvoice(
        reference = "INV-7F3K9Q2M4XHB",
        address = ua,
        amountZat = 150_000_000,
        note = "Two coffees, table 4",
        createdAt = 0,
    )

    private fun payment(zat: Long, memo: String?, mined: Long?, hash: String = "tx$zat$mined") =
        ReceivedPayment(hash, zat, memo, mined)

    @Test
    fun referencesAreRandomAndReadable() {
        val random = SecureRandom()
        val refs = (1..2000).map { ZcashInvoices.newReference(random) }.toSet()
        assertEquals(2000, refs.size)
        refs.forEach { assertTrue(it, ZcashInvoices.isReference(it)) }
        assertFalse(ZcashInvoices.isReference("INV-ILOU00000000"))
    }

    // The invoice is a request any ZIP 321 wallet pays, and this wallet reads it back unchanged
    @Test
    fun invoiceIsAZip321RequestWithOnlyTheReferenceInTheMemo() {
        assertEquals("zcash:$ua?amount=1.5&memo=SU5WLTdGM0s5UTJNNFhIQg", invoice.uri)
        val payment = Zip321.parse(invoice.uri).payments.single()
        assertEquals(ua, payment.address)
        assertEquals(0, BigDecimal("1.5").compareTo(payment.amount))
        assertEquals(Zip321Memo.Text("INV-7F3K9Q2M4XHB"), payment.memoView)
        assertFalse("the note stays on the device", invoice.uri.contains("coffee"))
    }

    @Test
    fun unpaidUntilAPaymentCarriesTheReference() {
        val other = listOf(payment(150_000_000, "INV-AAAAAAAAAAAA", 100), payment(150_000_000, null, 100))
        assertEquals(InvoiceStatus.Unpaid, ZcashInvoices.progress(invoice, other, 200).status)
    }

    @Test
    fun confirmingWhileInTheMempoolOrRecent() {
        val mempool = ZcashInvoices.progress(invoice, listOf(payment(150_000_000, invoice.reference, null)), 200)
        assertEquals(InvoiceStatus.Confirming(150_000_000, 0), mempool.status)
        val recent = ZcashInvoices.progress(invoice, listOf(payment(150_000_000, invoice.reference, 195)), 200)
        assertEquals(InvoiceStatus.Confirming(150_000_000, 6), recent.status)
    }

    @Test
    fun paidOnceConfirmed() {
        val p = ZcashInvoices.progress(invoice, listOf(payment(150_000_000, "Thanks! ${invoice.reference}", 191)), 200)
        assertEquals(InvoiceStatus.Paid(150_000_000, 0), p.status)
        assertEquals(1, p.payments.size)
    }

    @Test
    fun severalPaymentsAddUp() {
        val payments = listOf(
            payment(100_000_000, invoice.reference, 100),
            payment(60_000_000, invoice.reference, 150),
        )
        assertEquals(InvoiceStatus.Paid(160_000_000, 10_000_000), ZcashInvoices.progress(invoice, payments, 200).status)
    }

    @Test
    fun underpaidSaysWhatIsMissing() {
        val p = ZcashInvoices.progress(invoice, listOf(payment(100_000_000, invoice.reference, 100)), 200)
        assertEquals(InvoiceStatus.Underpaid(100_000_000, 50_000_000), p.status)
    }

    @Test
    fun amounts() {
        assertEquals(150_000_000L, ZcashInvoices.parseAmount("1.5"))
        assertEquals(150_000_000L, ZcashInvoices.parseAmount(" 1,5 "))
        assertEquals(1L, ZcashInvoices.parseAmount("0.00000001"))
        assertNull(ZcashInvoices.parseAmount("0"))
        assertNull(ZcashInvoices.parseAmount("-1"))
        assertNull(ZcashInvoices.parseAmount("0.000000001"))
        assertNull(ZcashInvoices.parseAmount("21000001"))
        assertNull(ZcashInvoices.parseAmount("abc"))
    }

    @Test
    fun storedFormIsStable() {
        // ZcashInvoiceStore keeps these names; a rename here would lose a merchant's invoices.
        val json = com.google.gson.Gson().toJson(invoice)
        assertEquals(
            """{"reference":"INV-7F3K9Q2M4XHB","address":"$ua","amountZat":150000000,""" +
                """"note":"Two coffees, table 4","createdAt":0}""",
            json,
        )
        assertEquals(invoice, com.google.gson.Gson().fromJson(json, ZcashInvoice::class.java))
    }
}
