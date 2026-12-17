package io.horizontalsystems.walletkit.core.adapters.zcash

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigDecimal

class Zip321Test {

    private val sapling = "ztestsapling10yy2ex5dcqkclhc7z7yrnjq2z6feyjad56ptwlfgmy77dmaqqrl9gyhprdx59qgmsnyfska2kez"
    private val transparent = "tmEZhbWHTpdKMw5it8YDspUXSMGQyFwovpU"
    private val unified = "utest1zkkkjfxkamagznjr6ayemffj2d2gacdwpzcyw669pvg06xevzqslpmm27zjsctlkstl2vsw62xrjktmzqcu4yu9zdhdxqz3kafa4j2q85y6mv74rax0mew4x56y6xu9j5x3uxkr3g7y"

    private fun assertRejected(uri: String, reason: Zip321Exception.Reason) {
        try {
            Zip321.parse(uri)
            fail("accepted $uri")
        } catch (e: Zip321Exception) {
            assertEquals(uri, reason, e.reason)
        }
    }

    // ZIP 321, "Examples": a single payment with a text memo and a message
    @Test
    fun zip321SinglePaymentExample() {
        val request = Zip321.parse(
            "zcash:$sapling?amount=1&memo=VGhpcyBpcyBhIHNpbXBsZSBtZW1vLg&message=Thank%20you%20for%20your%20purchase"
        )
        val payment = request.payments.single()
        assertEquals(sapling, payment.address)
        assertEquals(0, BigDecimal.ONE.compareTo(payment.amount))
        assertEquals(Zip321Memo.Text("This is a simple memo."), payment.memoView)
        assertEquals("Thank you for your purchase", payment.message)
    }

    // ZIP 321, "Examples": two payments, a transparent one and a shielded one with a unicode memo
    @Test
    fun zip321MultiplePaymentsExample() {
        val request = Zip321.parse(
            "zcash:?address=$transparent&amount=123.456&address.1=$sapling&amount.1=0.789" +
                "&memo.1=VGhpcyBpcyBhIHVuaWNvZGUgbWVtbyDinKjwn6aE8J-PhvCfjok"
        )
        assertEquals(2, request.payments.size)
        assertEquals(transparent, request.payments[0].address)
        assertNull(request.payments[0].memo)
        assertEquals(Zip321Memo.Text("This is a unicode memo ✨🦄🏆🎉"), request.payments[1].memoView)
        assertEquals(0, BigDecimal("124.245").compareTo(request.total))
    }

    // What ZeroKnowledgeForum's escrow asks for: the deposit memo is a 32-byte hash that ties the
    // payment to the deal; the wallet pads it with zeros (zkf-testnet `zip321_uri`)
    @Test
    fun binaryReferenceMemoIsKeptByteForByte() {
        val hash = ByteArray(32) { (0xF0 + it % 16).toByte() }
        val memo = Zip321Text.base64Url(hash)
        val request = Zip321.parse("zcash:$unified?amount=0.01&memo=$memo")
        val payment = request.payments.single()
        assertArrayEquals(hash, payment.memo)
        assertEquals(Zip321Memo.Reference(Zip321Text.hex(hash)), payment.memoView)
        // The SDK gets the very same bytes back
        assertEquals("zcash:?address=$unified&amount=0.01&memo=$memo", request.canonicalUri())
    }

    @Test
    fun referenceEndingInZerosIsShownWhole() {
        val hash = ByteArray(32) { if (it < 30) 0xEE.toByte() else 0 }
        val view = Zip321Memo.of(hash + ByteArray(480))
        assertEquals(Zip321Memo.Reference(Zip321Text.hex(hash)), view)
    }

    @Test
    fun memoKinds() {
        assertEquals(Zip321Memo.Empty, Zip321Memo.of(ByteArray(512)))
        assertEquals(Zip321Memo.Empty, Zip321Memo.of(byteArrayOf(0xF6.toByte()) + ByteArray(511)))
        val data = ByteArray(100) { 0xF5.toByte() }
        assertEquals(Zip321Memo.Binary(100, Zip321Text.hex(data.copyOf(16))), Zip321Memo.of(data))
        // Control characters are not text a person can read
        assertTrue(Zip321Memo.of(byteArrayOf(0x41, 0x07, 0x42)) is Zip321Memo.Reference)
    }

    @Test
    fun canonicalUriKeepsOnlyWhatPays() {
        val request = Zip321.parse("zcash:$sapling?amount=050.500&label=Shop&message=Hi&foo=bar")
        assertEquals("zcash:?address=$sapling&amount=50.5", request.canonicalUri())
        assertEquals("Shop", request.payments.single().label)
    }

    @Test
    fun indicesNeedNotBeSequential() {
        val request = Zip321.parse("zcash:?address.7=$sapling&amount.7=1&address=$unified&amount=2")
        assertEquals(listOf(unified, sapling), request.payments.map { it.address })
        assertEquals("zcash:?address=$unified&amount=2&address.1=$sapling&amount.1=1", request.canonicalUri())
    }

    @Test
    fun validAmounts() {
        for (amount in listOf("50.00", "50", "050", "0.5", "00.500", "21000000", "0.00000001")) {
            Zip321.parse("zcash:$sapling?amount=$amount")
        }
    }

    @Test
    fun invalidAmounts() {
        for (amount in listOf("50,000.00", "50,00", "50.", ".5", "0.123456789", "-1", "1e3", "21000000.00000001")) {
            assertRejected("zcash:$sapling?amount=$amount", Zip321Exception.Reason.BadAmount)
        }
    }

    @Test
    fun grammarViolations() {
        val malformed = Zip321Exception.Reason.Malformed
        assertRejected("zcash://$sapling?amount=1", malformed)
        assertRejected("bitcoin:$sapling?amount=1", malformed)
        assertRejected("zcash:", malformed)
        // index 0 and leading zeros are not indices
        assertRejected("zcash:?address.0=$sapling&amount.0=1", malformed)
        assertRejected("zcash:?address.01=$sapling&amount.01=1", malformed)
        assertRejected("zcash:?address.10000=$sapling&amount.10000=1", malformed)
        // no %-escapes outside label, message and other parameters
        assertRejected("zcash:$sapling?%61mount=1", malformed)
        assertRejected("zcash:%74mEZhbWHTpdKMw5it8YDspUXSMGQyFwovpU?amount=1", malformed)
        assertRejected("zcash:$sapling?amount=1&message=a b", malformed)
        assertRejected("zcash:$sapling?amount=1&message=%E2%9C", malformed)
    }

    @Test
    fun amountWithEscapeIsRejected() {
        assertRejected("zcash:$sapling?amount=1%30", Zip321Exception.Reason.BadAmount)
    }

    @Test
    fun duplicates() {
        assertRejected("zcash:$sapling?amount=1.234&amount=2.345", Zip321Exception.Reason.Duplicate)
        assertRejected(
            "zcash:?address.1=$sapling&amount.1=1.234&amount.1=2.345",
            Zip321Exception.Reason.Duplicate
        )
        assertRejected("zcash:$sapling?address=$unified&amount=1", Zip321Exception.Reason.Duplicate)
    }

    @Test
    fun everyPaymentNeedsAnAddress() {
        assertRejected(
            "zcash:?amount=3491405.05201255&address.1=$sapling&amount.1=1",
            Zip321Exception.Reason.MissingAddress
        )
        assertRejected("zcash:$sapling?amount=1&amount.1=2", Zip321Exception.Reason.MissingAddress)
    }

    @Test
    fun everyPaymentNeedsAnAmount() {
        assertRejected("zcash:$sapling?memo=VGhpcw", Zip321Exception.Reason.MissingAmount)
    }

    @Test
    fun memoRules() {
        val bad = Zip321Exception.Reason.BadMemo
        assertRejected("zcash:$transparent?amount=1&memo=VGhpcw", bad)
        assertRejected("zcash:$sapling?amount=1&memo=VGhpcw==", bad)
        assertRejected("zcash:$sapling?amount=1&memo=VGh+cw", bad)
        assertRejected("zcash:$sapling?amount=1&memo=VGh/cw", bad)
        assertRejected("zcash:$sapling?amount=1&memo=VGhpc", bad)
        val tooLong = Zip321Text.base64Url(ByteArray(513) { 1 })
        assertRejected("zcash:$sapling?amount=1&memo=$tooLong", bad)
        val longest = Zip321Text.base64Url(ByteArray(512) { 1 })
        assertEquals(512, Zip321.parse("zcash:$sapling?amount=1&memo=$longest").payments.single().memo!!.size)
    }

    @Test
    fun requiredParametersThisWalletDoesNotKnow() {
        assertRejected("zcash:$sapling?amount=1&req-futureparam=x", Zip321Exception.Reason.Unsupported)
        assertRejected("zcash:$unified?req-asset=AAEC", Zip321Exception.Reason.Unsupported)
        // an unknown parameter without req- is ignored
        Zip321.parse("zcash:$sapling?amount=1&futureparam=x&flag")
    }

    @Test
    fun hiddenCharactersInLabelsAreRevealed() {
        val label = Zip321.parse("zcash:$sapling?amount=1&label=shop%E2%80%AEevil%E2%80%8B").payments.single().label!!
        assertEquals("shop⟦U+202E⟧evil⟦U+200B⟧", Zip321Text.revealHidden(label))
        assertEquals("Café ✨", Zip321Text.revealHidden("Café ✨"))
    }

    @Test
    fun whichLinksOpenTheRequestScreen() {
        assertTrue(Zip321.needsRequestScreen("zcash:$unified?amount=1&memo=AAAA"))
        assertTrue(Zip321.needsRequestScreen("ZCASH:$unified?amount=1&memo=AAAA"))
        assertTrue(Zip321.needsRequestScreen("zcash:?address=$unified&amount=1"))
        assertTrue(Zip321.needsRequestScreen("zcash:$unified?amount=1&address.1=$sapling&amount.1=1"))
        assertTrue(Zip321.needsRequestScreen("zcash:$unified?amount=1&req-x=1"))
        // the plain send form already pays these
        assertFalse(Zip321.needsRequestScreen("zcash:$unified"))
        assertFalse(Zip321.needsRequestScreen("zcash:$unified?amount=1&label=Shop"))
        assertFalse(Zip321.needsRequestScreen("bitcoin:abc?memo=AAAA"))
    }
}
