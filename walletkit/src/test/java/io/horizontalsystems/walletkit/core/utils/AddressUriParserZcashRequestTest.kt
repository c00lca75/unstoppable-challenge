package io.horizontalsystems.walletkit.core.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The send form reads a scanned link with [AddressUriParser] and keeps only its address. A Zcash
 * payment request whose memo or other payments that would drop is refused there, so a deposit
 * is never sent without the memo that tells the recipient what it pays for.
 */
class AddressUriParserZcashRequestTest {
    private val parser = AddressUriParser(null, null)
    private val ua = "utest1zkkkjfxkamagznjr6ayemffj2d2gacdwpzcyw669pvg06xevzqslpmm27zjsctlkstl2vsw62xrjktmzqcu4yu9zdhdxqz3kafa4j2q85y6mv74rax0mew4x56y6xu9j5x3uxkr3g7y"

    @Test
    fun requestWithMemoIsNotReadAsAnAddress() {
        assertEquals(AddressUriResult.PaymentRequest, parser.parse("zcash:$ua?amount=1&memo=8PHy8_T19vf4-fr7_P3-_wABAgMEBQYHCAkKCwwNDg8"))
    }

    @Test
    fun requestWithSeveralPaymentsIsNotReadAsAnAddress() {
        assertEquals(AddressUriResult.PaymentRequest, parser.parse("zcash:?address=$ua&amount=1&address.1=$ua&amount.1=2"))
    }

    @Test
    fun plainZcashLinkStillFillsTheForm() {
        val result = parser.parse("zcash:$ua?amount=1.5&label=Shop")
        assertTrue(result is AddressUriResult.Uri)
        assertEquals(ua, (result as AddressUriResult.Uri).addressUri.address.substringAfter("zcash:"))
    }

    @Test
    fun otherChainsAreUntouched() {
        assertTrue(parser.parse("bitcoin:bc1qndm0dw0clq4ucr3gnrvpjdculf9xqje3g53gc7?amount=1&memo=x") is AddressUriResult.Uri)
    }
}
