package io.horizontalsystems.walletkit.modules.zcashinvoice

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.horizontalsystems.walletkit.R
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.ui.compose.components.subhead2_grey
import io.horizontalsystems.walletkit.ui.compose.components.subhead2_jacob
import io.horizontalsystems.walletkit.ui.compose.components.subhead2_lucian
import io.horizontalsystems.walletkit.ui.compose.components.subhead2_remus
import java.math.BigDecimal
import java.text.DateFormat
import java.util.Date

internal fun formatZec(zatoshi: Long): String =
    App.numberFormatter.formatCoinFull(BigDecimal.valueOf(zatoshi, ZcashInvoices.DECIMALS), "ZEC", ZcashInvoices.DECIMALS)

internal fun formatDate(epochMillis: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(epochMillis))

/** The invoice's status in one line, coloured by how far it got. */
@Composable
internal fun InvoiceStatusText(status: InvoiceStatus) {
    when (status) {
        InvoiceStatus.Unpaid -> subhead2_grey(text = stringResource(R.string.ZcashInvoice_Status_Unpaid))
        is InvoiceStatus.Confirming -> subhead2_jacob(
            text = stringResource(
                R.string.ZcashInvoice_Status_Confirming,
                formatZec(status.receivedZat),
                status.confirmations,
                ZcashInvoices.CONFIRMATIONS,
            )
        )
        is InvoiceStatus.Underpaid -> subhead2_lucian(
            text = stringResource(R.string.ZcashInvoice_Status_Underpaid, formatZec(status.missingZat))
        )
        is InvoiceStatus.Paid -> subhead2_remus(
            text = if (status.extraZat > 0) {
                stringResource(R.string.ZcashInvoice_Status_Overpaid, formatZec(status.extraZat))
            } else {
                stringResource(R.string.ZcashInvoice_Status_Paid)
            }
        )
    }
}
