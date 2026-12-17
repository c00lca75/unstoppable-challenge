package io.horizontalsystems.walletkit.modules.zcashinvoice

import io.horizontalsystems.walletkit.core.adapters.zcash.Zip321Text
import com.google.gson.annotations.SerializedName
import java.math.BigDecimal
import java.security.SecureRandom

/**
 * An invoice the wallet asked to be paid: a ZIP 321 request for [amountZat] to [address].
 *
 * The memo of the request carries only [reference], a random code that ties the payment to
 * the invoice. What the invoice is for ([note]) stays on this device: nothing about the sale
 * travels with the payment. The memo is encrypted to the merchant, and even the merchant's
 * viewing key shows the payer only a code.
 *
 * [address] is a fresh shielded address made for this invoice, so two customers cannot tell
 * that they paid the same merchant.
 */
// Stored as JSON by ZcashInvoiceStore; the names are pinned so a minified build reads them back.
data class ZcashInvoice(
    @SerializedName("reference") val reference: String,
    @SerializedName("address") val address: String,
    @SerializedName("amountZat") val amountZat: Long,
    @SerializedName("note") val note: String,
    @SerializedName("createdAt") val createdAt: Long,
) {
    val amount: BigDecimal get() = BigDecimal.valueOf(amountZat, ZcashInvoices.DECIMALS)

    /** The ZIP 321 request a customer's wallet pays. */
    val uri: String
        get() = "zcash:$address?amount=${amount.stripTrailingZeros().toPlainString()}" +
            "&memo=${Zip321Text.base64Url(reference.toByteArray(Charsets.UTF_8))}"
}

/** A payment the wallet received: what an invoice is matched against. */
data class ReceivedPayment(
    val transactionHash: String,
    val valueZat: Long,
    val memo: String?,
    /** The block it was mined in, or null while it waits in the mempool. */
    val minedHeight: Long?,
)

/** Where an invoice stands, from the payments that carry its reference. */
sealed class InvoiceStatus {
    /** Nothing has arrived. */
    object Unpaid : InvoiceStatus()

    /** Payments have arrived, but not all are confirmed yet. */
    data class Confirming(val receivedZat: Long, val confirmations: Long) : InvoiceStatus()

    /** Confirmed payments add up to less than the amount. */
    data class Underpaid(val receivedZat: Long, val missingZat: Long) : InvoiceStatus()

    /** Confirmed payments add up to at least the amount. */
    data class Paid(val receivedZat: Long, val extraZat: Long) : InvoiceStatus()
}

data class InvoiceProgress(val status: InvoiceStatus, val payments: List<ReceivedPayment>)

object ZcashInvoices {
    const val DECIMALS = 8

    /** Blocks after which a payment counts as settled (the wallet's own threshold for spending). */
    const val CONFIRMATIONS = 10

    private const val PREFIX = "INV-"
    private const val CODE_LENGTH = 12

    // Crockford base32: no I, L, O, U, so a code read aloud or typed is not misread
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    private val referenceRegex = Regex("INV-[0-9A-HJKMNP-TV-Z]{$CODE_LENGTH}")

    /** A new reference: 60 random bits, so two invoices never share one by chance. */
    fun newReference(random: SecureRandom = SecureRandom()): String =
        PREFIX + (1..CODE_LENGTH).map { ALPHABET[random.nextInt(ALPHABET.length)] }.joinToString("")

    fun isReference(text: String): Boolean = referenceRegex.matches(text)

    /**
     * The invoice's progress from the payments the wallet received: those whose memo carries its
     * reference. [tip] is the latest block the wallet knows, or null before it has one.
     */
    fun progress(invoice: ZcashInvoice, received: List<ReceivedPayment>, tip: Long?): InvoiceProgress {
        val payments = received.filter { it.memo?.contains(invoice.reference) == true && it.valueZat > 0 }
        val total = payments.sumOf { it.valueZat }
        val confirmations = payments.minOfOrNull { confirmations(it, tip) } ?: 0
        val status = when {
            payments.isEmpty() -> InvoiceStatus.Unpaid
            confirmations < CONFIRMATIONS -> InvoiceStatus.Confirming(total, confirmations)
            total < invoice.amountZat -> InvoiceStatus.Underpaid(total, invoice.amountZat - total)
            else -> InvoiceStatus.Paid(total, total - invoice.amountZat)
        }
        return InvoiceProgress(status, payments)
    }

    private fun confirmations(payment: ReceivedPayment, tip: Long?): Long {
        val mined = payment.minedHeight ?: return 0
        return if (tip == null || tip < mined) 0 else tip - mined + 1
    }

    /** "1.5" ZEC as zatoshi, or null when it is not a positive amount with at most 8 decimals. */
    fun parseAmount(text: String): Long? {
        val value = text.trim().replace(',', '.').toBigDecimalOrNull() ?: return null
        val valid = value.signum() > 0 && value.stripTrailingZeros().scale() <= DECIMALS &&
            value <= BigDecimal(MAX_ZEC)
        return if (valid) value.movePointRight(DECIMALS).longValueExact() else null
    }

    private const val MAX_ZEC = 21_000_000
}
