package io.horizontalsystems.walletkit.modules.zcashinvoice

import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.alexzhirkevich.qrose.options.QrErrorCorrectionLevel
import io.github.alexzhirkevich.qrose.rememberQrCodePainter
import io.horizontalsystems.designkit.components.ButtonVariant
import io.horizontalsystems.designkit.components.HSButton
import io.horizontalsystems.designkit.theme.ComposeAppTheme
import io.horizontalsystems.walletkit.R
import io.horizontalsystems.walletkit.entities.Wallet
import io.horizontalsystems.walletkit.helpers.HudHelper
import io.horizontalsystems.walletkit.modules.nav3.HSNavigation
import io.horizontalsystems.walletkit.modules.nav3.HSPage
import io.horizontalsystems.walletkit.ui.compose.TranslatableString
import io.horizontalsystems.walletkit.ui.compose.components.CellUniversalLawrenceSection
import io.horizontalsystems.walletkit.ui.compose.components.HSpacer
import io.horizontalsystems.walletkit.ui.compose.components.InfoText
import io.horizontalsystems.walletkit.ui.compose.components.MenuItem
import io.horizontalsystems.walletkit.ui.compose.components.RowUniversal
import io.horizontalsystems.walletkit.ui.compose.components.TextImportantWarning
import io.horizontalsystems.walletkit.ui.compose.components.VSpacer
import io.horizontalsystems.walletkit.ui.compose.components.headline1_leah
import io.horizontalsystems.walletkit.ui.compose.components.subhead1_leah
import io.horizontalsystems.walletkit.ui.compose.components.subhead2_grey
import io.horizontalsystems.walletkit.ui.helpers.TextHelper
import io.horizontalsystems.walletkit.uiv3.components.HSScaffold
import kotlinx.serialization.Serializable

/** One invoice: the QR code the customer scans, and where the payment stands. */
@Serializable
data class ZcashInvoicePage(val wallet: Wallet, val reference: String) : HSPage() {

    @Composable
    override fun GetContent(navigation: HSNavigation) {
        val viewModel: ZcashInvoicesViewModel = viewModel(
            key = "invoice-$reference",
            factory = ZcashInvoicesViewModel.Factory(wallet, reference),
        )
        val uiState = viewModel.uiState
        val item = uiState.items.firstOrNull()

        LaunchedEffect(uiState.deleted) {
            if (uiState.deleted) navigation.removeLastOrNull()
        }

        HSScaffold(
            title = stringResource(R.string.ZcashInvoice_Invoice),
            onBack = { navigation.removeLastOrNull() },
            menuItems = listOf(
                MenuItem(
                    title = TranslatableString.ResString(R.string.Button_Delete),
                    icon = R.drawable.trash_24,
                    tint = ComposeAppTheme.colors.lucian,
                    onClick = viewModel::onDelete,
                ),
            ),
        ) {
            if (item != null) InvoiceContent(item, uiState.synced)
        }
    }
}

@Composable
private fun InvoiceContent(item: InvoiceItem, synced: Boolean) {
    val invoice = item.invoice
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        VSpacer(12.dp)
        InvoiceQrCode(invoice.uri)
        VSpacer(16.dp)
        headline1_leah(text = formatZec(invoice.amountZat), textAlign = TextAlign.Center)
        VSpacer(4.dp)
        InvoiceStatusText(item.progress.status)
        VSpacer(16.dp)
        ShareButtons(invoice.uri)
        VSpacer(24.dp)
        if (!synced) {
            TextImportantWarning(
                modifier = Modifier.padding(horizontal = 16.dp),
                text = stringResource(R.string.ZcashInvoice_NotSynced),
            )
            VSpacer(12.dp)
        }
        InvoiceDetails(invoice)
        if (item.progress.payments.isNotEmpty()) {
            VSpacer(24.dp)
            CellUniversalLawrenceSection(item.progress.payments) { payment ->
                PaymentRow(payment)
            }
        }
        InfoText(text = stringResource(R.string.ZcashInvoice_InvoiceDescription))
        VSpacer(32.dp)
    }
}

@Composable
private fun InvoiceQrCode(uri: String) {
    val painter = rememberQrCodePainter(uri) {
        errorCorrectionLevel = QrErrorCorrectionLevel.Medium
    }
    Box(
        modifier = Modifier
            .size(260.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(Color.White)
            .padding(16.dp),
    ) {
        Image(
            painter = painter,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.FillWidth,
            contentDescription = null,
        )
    }
}

@Composable
private fun ShareButtons(uri: String) {
    val context = LocalContext.current
    val view = LocalView.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HSButton(
            modifier = Modifier.weight(1f),
            title = stringResource(R.string.Button_Copy),
            variant = ButtonVariant.Secondary,
            onClick = {
                TextHelper.copyText(uri)
                HudHelper.showSuccessMessage(view, R.string.Hud_Text_Copied)
            },
        )
        HSButton(
            modifier = Modifier.weight(1f),
            title = stringResource(R.string.Button_Share),
            variant = ButtonVariant.Secondary,
            onClick = {
                val send = Intent(Intent.ACTION_SEND).apply {
                    putExtra(Intent.EXTRA_TEXT, uri)
                    type = "text/plain"
                }
                context.startActivity(Intent.createChooser(send, null))
            },
        )
    }
}

@Composable
private fun InvoiceDetails(invoice: ZcashInvoice) {
    val rows = buildList<@Composable () -> Unit> {
        if (invoice.note.isNotBlank()) {
            add { DetailRow(stringResource(R.string.ZcashInvoice_Note), invoice.note) }
        }
        add { DetailRow(stringResource(R.string.ZcashInvoice_Reference), invoice.reference) }
        add { DetailRow(stringResource(R.string.ZcashInvoice_Address), invoice.address, middleEllipsis = true) }
        add { DetailRow(stringResource(R.string.ZcashInvoice_Created), formatDate(invoice.createdAt)) }
    }
    CellUniversalLawrenceSection(rows)
}

@Composable
private fun DetailRow(title: String, value: String, middleEllipsis: Boolean = false) {
    RowUniversal(modifier = Modifier.padding(horizontal = 16.dp)) {
        subhead2_grey(text = title)
        HSpacer(16.dp)
        subhead1_leah(
            modifier = Modifier.weight(1f),
            text = if (middleEllipsis) shorten(value) else value,
            textAlign = TextAlign.End,
            overflow = TextOverflow.Ellipsis,
            maxLines = if (middleEllipsis) 1 else Int.MAX_VALUE,
        )
    }
}

@Composable
private fun PaymentRow(payment: ReceivedPayment) {
    RowUniversal(modifier = Modifier.padding(horizontal = 16.dp)) {
        Column(modifier = Modifier.weight(1f)) {
            subhead1_leah(text = shorten(payment.transactionHash), maxLines = 1)
            subhead2_grey(
                text = if (payment.minedHeight == null) {
                    stringResource(R.string.ZcashInvoice_PaymentPending)
                } else {
                    stringResource(R.string.ZcashInvoice_PaymentMined, payment.minedHeight)
                },
            )
        }
        HSpacer(16.dp)
        subhead1_leah(text = formatZec(payment.valueZat), maxLines = 1)
    }
}

private fun shorten(text: String): String =
    if (text.length <= 20) text else "${text.take(10)}…${text.takeLast(8)}"
