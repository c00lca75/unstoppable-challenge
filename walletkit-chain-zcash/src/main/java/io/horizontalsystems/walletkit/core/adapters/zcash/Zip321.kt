package io.horizontalsystems.walletkit.core.adapters.zcash

import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Base64

/**
 * A ZIP 321 payment request (https://zips.z.cash/zip-0321): one or more payments that are paid
 * together, in one transaction.
 *
 * The general address-URI parser of the wallet keeps one address, one amount and a text memo.
 * That is not enough for a request whose memo is binary (a merchant's invoice id, an escrow's
 * deposit reference) or that pays several addresses: such a request is parsed here, shown in
 * full and handed to the SDK exactly as shown, see [canonicalUri].
 */
data class Zip321Request(val payments: List<Zip321Payment>) {
    val total: BigDecimal
        get() = payments.fold(BigDecimal.ZERO) { sum, p -> sum + p.amount }

    /**
     * The request as the SDK is given it: only what pays (address, amount, memo), in the order
     * the payments were shown, with no text the SDK could read differently from the screen.
     */
    fun canonicalUri(): String {
        val params = payments.flatMapIndexed { i, p ->
            val suffix = if (i == 0) "" else ".$i"
            listOfNotNull(
                "address$suffix=${p.address}",
                "amount$suffix=${p.amount.stripTrailingZeros().toPlainString()}",
                p.memo?.let { "memo$suffix=${Zip321Text.base64Url(it)}" },
            )
        }
        return "zcash:?" + params.joinToString("&")
    }
}

/**
 * One payment of a [Zip321Request].
 *
 * @param memo the memo bytes as the request carries them (at most 512), or null for no memo.
 * The SDK pads them with zero bytes to 512.
 */
class Zip321Payment(
    val address: String,
    val amount: BigDecimal,
    val memo: ByteArray?,
    val label: String?,
    val message: String?,
) {
    val memoView: Zip321Memo? get() = memo?.let { Zip321Memo.of(it) }

    override fun equals(other: Any?): Boolean =
        other is Zip321Payment && address == other.address && amount.compareTo(other.amount) == 0 &&
            (memo?.contentEquals(other.memo) ?: (other.memo == null)) &&
            label == other.label && message == other.message

    override fun hashCode(): Int = address.hashCode() * 31 + amount.stripTrailingZeros().hashCode()

    override fun toString(): String =
        "Zip321Payment($address, $amount, memo=${memo?.let { Zip321Text.hex(it) }}, label=$label, message=$message)"
}

/** What a memo means to the person who pays, by ZIP 302. */
sealed class Zip321Memo {
    /** A text memo. */
    data class Text(val text: String) : Zip321Memo()

    /**
     * A short binary value, at most 32 bytes and zeros after it: a payment reference, such as a
     * hash that ties the payment to an invoice or a deal without revealing it. [hex] is the full
     * first 32 bytes, so a reference that ends in zero bytes is shown whole.
     */
    data class Reference(val hex: String) : Zip321Memo()

    /** Other binary data: [size] bytes up to the last non-zero byte. */
    data class Binary(val size: Int, val hexPrefix: String) : Zip321Memo()

    /** The memo says "no memo" (ZIP 302: 0xF6 then zeros), or is all zeros. */
    object Empty : Zip321Memo()

    companion object {
        private const val REFERENCE_BYTES = 32

        fun of(bytes: ByteArray): Zip321Memo {
            val length = bytes.indexOfLast { it != 0.toByte() } + 1
            val first = if (length == 0) 0 else bytes[0].toInt() and 0xFF
            // ZIP 302: a first byte up to 0xF4 starts text
            val text = if (length > 0 && first <= 0xF4) utf8Text(bytes.copyOf(length)) else null
            return when {
                length == 0 || first == 0xF6 && length == 1 -> Empty
                text != null -> Text(text)
                length <= REFERENCE_BYTES -> Reference(Zip321Text.hex(bytes.copyOf(REFERENCE_BYTES)))
                else -> Binary(length, Zip321Text.hex(bytes.copyOf(16)))
            }
        }

        // Text only if it is valid UTF-8 a person can read: no control characters but line
        // breaks and tabs. Anything else is shown as data, never as garbled letters.
        private fun utf8Text(bytes: ByteArray): String? {
            val text = Zip321Text.utf8(bytes) ?: return null
            return text.takeIf { t -> t.all { it == '\n' || it == '\t' || !Character.isISOControl(it) } }
        }
    }
}

class Zip321Exception(val reason: Reason, val detail: String) : Exception("$reason: $detail") {
    enum class Reason {
        /** Not a ZIP 321 URI, or it breaks the grammar. */
        Malformed,

        /** The same parameter appears twice for one payment. */
        Duplicate,

        /** A payment has parameters but no address. */
        MissingAddress,

        /** A payment does not name an amount: this wallet pays requests with fixed amounts only. */
        MissingAmount,

        /** An amount is malformed or above 21 000 000 ZEC. */
        BadAmount,

        /** A memo is malformed, too long, or attached to a transparent address. */
        BadMemo,

        /** The request needs a feature this wallet does not have (`req-` parameters, custom assets). */
        Unsupported,
    }
}

object Zip321 {
    const val MAX_MEMO_BYTES = 512
    const val MAX_PAYMENTS = 100
    private val MAX_AMOUNT = BigDecimal(21_000_000)

    private val nameRegex = Regex("^([A-Za-z][A-Za-z0-9+\\-]*)(\\.[1-9][0-9]{0,3})?$")
    private val addressRegex = Regex("^[A-Za-z0-9]+$")
    private val amountRegex = Regex("^[0-9]+(\\.[0-9]{1,8})?$")
    private val indexedName = Regex("\\.[0-9]+$")
    private val base64UrlRegex = Regex("^[A-Za-z0-9_\\-]*$")

    // RFC 3986 unreserved, the sub-delims ZIP 321 allows, ':' and '@'; '%' starts an escape
    private const val QCHARS = "-._~!$'()*+,;:@"

    private const val SCHEME = "zcash:"

    /**
     * Whether [link] is a Zcash payment request that the plain send form cannot pay faithfully:
     * it carries a memo, pays more than one address, or names a `req-` parameter. Such a request
     * opens the payment request screen, whether it is valid or not, so a broken one is explained
     * there rather than half-read by the plain form.
     */
    fun needsRequestScreen(link: String): Boolean =
        link.startsWith(SCHEME, ignoreCase = true) &&
            link.substringAfter('?', "").split('&').any { param ->
                val name = param.substringBefore('=').lowercase()
                name.startsWith("memo") || name.startsWith("req-") || name.startsWith("address") ||
                    indexedName.containsMatchIn(name)
            }

    /** Parses [uri] by ZIP 321, or throws [Zip321Exception] saying why it cannot be paid. */
    fun parse(uri: String): Zip321Request {
        if (!uri.startsWith(SCHEME, ignoreCase = true)) malformed("the link is not a zcash: payment request")
        val rest = uri.substring(SCHEME.length)
        if (rest.startsWith("//")) malformed("zcash:// is not a payment request")

        val path = rest.substringBefore('?')
        val query = if (rest.contains('?')) rest.substringAfter('?') else null
        if (path.isEmpty() && query == null) malformed("the request is empty")

        val byIndex = parameters(path, query.orEmpty())
        if (byIndex.size > MAX_PAYMENTS) fail(Zip321Exception.Reason.Unsupported, "more than $MAX_PAYMENTS payments")
        if (byIndex.isEmpty()) malformed("the request names no payment")
        return Zip321Request(byIndex.map { (index, params) -> payment(index, params) })
    }

    // index -> name -> value, by index; the path address is the payment without an index (0)
    private fun parameters(path: String, query: String): Map<Int, Map<String, String?>> {
        val byIndex = sortedMapOf<Int, MutableMap<String, String?>>()
        if (path.isNotEmpty()) {
            if (!addressRegex.matches(path)) malformed("the address has characters an address cannot have")
            byIndex.getOrPut(0) { mutableMapOf() }["address"] = path
        }
        query.split('&').filter { it.isNotEmpty() }.forEach { param ->
            val key = param.substringBefore('=')
            val match = nameRegex.matchEntire(key) ?: malformed("\"$key\" is not a parameter name")
            val name = match.groupValues[1]
            val index = match.groupValues[2].takeIf { it.isNotEmpty() }?.drop(1)?.toInt() ?: 0
            val params = byIndex.getOrPut(index) { mutableMapOf() }
            if (params.containsKey(name)) fail(Zip321Exception.Reason.Duplicate, "\"$key\" appears more than once")
            params[name] = if (param.contains('=')) param.substringAfter('=') else null
        }
        return byIndex
    }

    private fun payment(index: Int, params: Map<String, String?>): Zip321Payment {
        val where = if (index == 0) "the payment" else "payment $index"

        params.keys.firstOrNull { it.startsWith("req-") }?.let {
            fail(Zip321Exception.Reason.Unsupported, "$where needs \"$it\", which this wallet does not know")
        }

        val address = params["address"]
            ?: fail(Zip321Exception.Reason.MissingAddress, "$where has no address")
        if (!addressRegex.matches(address)) malformed("the address of $where has characters an address cannot have")

        val amountText = params["amount"]
            ?: fail(Zip321Exception.Reason.MissingAmount, "$where does not name an amount")
        if (!amountRegex.matches(amountText)) {
            fail(Zip321Exception.Reason.BadAmount, "\"$amountText\" is not an amount")
        }
        val amount = BigDecimal(amountText)
        if (amount > MAX_AMOUNT) {
            fail(Zip321Exception.Reason.BadAmount, "$where asks for more than 21 000 000 ZEC")
        }

        val memo = params["memo"]?.let { decodeMemo(it, where) }
        if (memo != null && isTransparent(address)) {
            fail(Zip321Exception.Reason.BadMemo, "$where attaches a memo to a transparent address")
        }

        return Zip321Payment(
            address = address,
            amount = amount,
            memo = memo,
            label = params["label"]?.let { decodeQchars(it, "label") },
            message = params["message"]?.let { decodeQchars(it, "message") },
        )
    }

    // Transparent addresses (t1, t3, tm, t2, and TEX: tex1, textest1) carry no memo field;
    // shielded and unified addresses start with z or u.
    private fun isTransparent(address: String) = address.startsWith("t", ignoreCase = true)

    private fun decodeMemo(value: String, where: String): ByteArray {
        if (!base64UrlRegex.matches(value)) {
            fail(Zip321Exception.Reason.BadMemo, "the memo of $where is not base64url without padding")
        }
        if (value.length % 4 == 1) {
            fail(Zip321Exception.Reason.BadMemo, "the memo of $where is cut short")
        }
        val bytes = try {
            Base64.getUrlDecoder().decode(value)
        } catch (expected: IllegalArgumentException) {
            fail(Zip321Exception.Reason.BadMemo, "the memo of $where is not base64url: ${expected.message}")
        }
        if (bytes.size > MAX_MEMO_BYTES) {
            fail(Zip321Exception.Reason.BadMemo, "the memo of $where is longer than 512 bytes")
        }
        return bytes
    }

    private fun decodeQchars(value: String, name: String): String {
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < value.length) {
            val c = value[i]
            when {
                c == '%' -> {
                    val hex = value.substring(i + 1, minOf(i + 3, value.length))
                    val byte = hex.takeIf { it.length == 2 }?.toIntOrNull(16)
                        ?: malformed("the $name has a broken %-escape")
                    out.write(byte)
                    i += 3
                }

                c.isLetterOrDigit() && c.code < 128 || QCHARS.indexOf(c) >= 0 -> {
                    out.write(c.code)
                    i++
                }

                else -> malformed("the $name has a character that must be %-escaped")
            }
        }
        return Zip321Text.utf8(out.toByteArray()) ?: malformed("the $name is not UTF-8")
    }

    private fun fail(reason: Zip321Exception.Reason, detail: String): Nothing =
        throw Zip321Exception(reason, detail)

    private fun malformed(detail: String): Nothing = fail(Zip321Exception.Reason.Malformed, detail)
}

/** Text helpers of ZIP 321 payment requests. */
object Zip321Text {
    // A text memo may have several lines; a line break hides nothing
    private const val NEWLINE = 0x0A

    /**
     * [text] with every character that can hide or reorder what is shown (bidi controls,
     * zero-width and other invisible format characters, control characters) written out as
     * ⟦U+XXXX⟧, so a label cannot pose as something it is not.
     */
    fun revealHidden(text: String): String = buildString {
        text.codePoints().forEach { cp ->
            val type = Character.getType(cp)
            val hidden = type == Character.FORMAT.toInt() || type == Character.CONTROL.toInt() ||
                type == Character.LINE_SEPARATOR.toInt() || type == Character.PARAGRAPH_SEPARATOR.toInt()
            if (hidden && cp != NEWLINE) append("⟦U+%04X⟧".format(cp)) else appendCodePoint(cp)
        }
    }

    fun base64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    /** [bytes] as UTF-8 text, or null if they are not valid UTF-8. */
    fun utf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }
}
