package io.horizontalsystems.walletkit.core.utils

/**
 * Tells a Zcash payment request (ZIP 321) that only the payment request screen can pay as it is
 * from a plain address link. The send form keeps one address and an amount; a request with a
 * memo, several payments or a `req-` parameter would lose part of what it asks for there, and a
 * payment without its memo can be lost to the recipient (an invoice or an escrow deposit is
 * recognised by its memo).
 */
object ZcashPaymentRequestLink {
    private const val SCHEME = "zcash:"
    private val indexedName = Regex("\\.[0-9]+$")

    fun needsRequestScreen(link: String): Boolean =
        link.startsWith(SCHEME, ignoreCase = true) &&
            link.substringAfter('?', "").split('&').any { param ->
                val name = param.substringBefore('=').lowercase()
                name.startsWith("memo") || name.startsWith("req-") || name.startsWith("address") ||
                    indexedName.containsMatchIn(name)
            }
}
