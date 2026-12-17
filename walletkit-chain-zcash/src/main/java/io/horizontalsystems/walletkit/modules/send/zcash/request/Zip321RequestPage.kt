package io.horizontalsystems.walletkit.modules.send.zcash.request

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import io.horizontalsystems.walletkit.R
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.core.adapters.zcash.Zip321Text
import io.horizontalsystems.walletkit.core.adapters.zcash.Zip321Memo
import io.horizontalsystems.walletkit.core.adapters.zcash.Zip321Payment
import io.horizontalsystems.walletkit.core.adapters.zcash.Zip321Request
import io.horizontalsystems.walletkit.core.ethereum.CautionViewItem
import io.horizontalsystems.walletkit.entities.Address
import io.horizontalsystems.walletkit.modules.multiswap.QuoteInfoRow
import io.horizontalsystems.walletkit.modules.nav3.HSNavigation
import io.horizontalsystems.walletkit.modules.nav3.HSPage
import io.horizontalsystems.walletkit.modules.send.SendConfirmationScreen
import io.horizontalsystems.designkit.theme.ComposeAppTheme
import io.horizontalsystems.walletkit.ui.compose.components.TextImportantError
import io.horizontalsystems.walletkit.ui.compose.components.VSpacer
import io.horizontalsystems.walletkit.uiv3.components.HSScaffold
import io.horizontalsystems.walletkit.uiv3.components.cell.hs
import kotlinx.serialization.Serializable

/** A ZIP 321 payment request opened from a QR code or a `zcash:` link. */
@Serializable
data class Zip321RequestPage(val uri: String) : HSPage() {

    @Composable
    override fun GetContent(navigation: HSNavigation) {
        val viewModel = viewModel<Zip321RequestViewModel>(factory = Zip321RequestViewModel.Factory(uri))
        when (val state = viewModel.state) {
            is Zip321RequestViewModel.State.Invalid -> InvalidRequestScreen(navigation, state)
            is Zip321RequestViewModel.State.Ready -> RequestScreen(navigation, viewModel, state)
        }
    }
}

@Composable
private fun RequestScreen(
    navigation: HSNavigation,
    viewModel: Zip321RequestViewModel,
    state: Zip321RequestViewModel.State.Ready,
) {
    val request = state.request
    val single = request.payments.singleOrNull()
    val token = state.wallet.token

    SendConfirmationScreen(
        navigation = navigation,
        coinMaxAllowedDecimals = token.decimals,
        feeCoinMaxAllowedDecimals = token.decimals,
        rate = viewModel.coinRate,
        feeCoinRate = viewModel.coinRate,
        sendResult = viewModel.sendResult,
        token = token,
        feeCoin = token.coin,
        amount = request.total,
        // One payment shows its address under the amount, as a plain send does; several are
        // listed one by one below
        address = single?.let { Address(hex = it.address, domain = it.label?.let(Zip321Text::revealHidden)) },
        contact = null,
        fee = viewModel.fee,
        memo = null,
        onClickSend = viewModel::onClickSend,
        sendEntryPointDestId = Zip321RequestPage::class,
        title = stringResource(R.string.Zip321_Title),
        error = viewModel.proposalError,
        cautions = cautions(request),
        sendEnabled = viewModel.proposal != null,
        onFailureShown = viewModel::onFailureShown,
        sendButtonTitle = stringResource(R.string.Zip321_Pay),
        additionalFields = { PaymentRows(request) },
    )
}

@Composable
private fun ColumnScope.PaymentRows(request: Zip321Request) {
    val several = request.payments.size > 1
    request.payments.forEachIndexed { index, payment ->
        if (several) {
            QuoteInfoRow(
                title = stringResource(R.string.Zip321_PaymentN, index + 1),
                value = App.numberFormatter.formatCoinFull(payment.amount, "ZEC", 8)
                    .hs(color = ComposeAppTheme.colors.leah),
            )
            QuoteInfoRow(
                title = stringResource(R.string.Zip321_To),
                value = payment.address.shorten().hs(color = ComposeAppTheme.colors.leah),
                valueSecondary = payment.label?.let { Zip321Text.revealHidden(it).hs },
            )
        }
        MemoRow(payment)
        payment.message?.let {
            QuoteInfoRow(
                title = stringResource(R.string.Zip321_Message),
                value = Zip321Text.revealHidden(it).hs(color = ComposeAppTheme.colors.leah),
            )
        }
    }
}

@Composable
private fun MemoRow(payment: Zip321Payment) {
    when (val memo = payment.memoView) {
        null, Zip321Memo.Empty -> Unit

        is Zip321Memo.Text -> QuoteInfoRow(
            title = stringResource(R.string.Send_Confirmation_HintMemo),
            value = Zip321Text.revealHidden(memo.text).hs(color = ComposeAppTheme.colors.leah),
        )

        is Zip321Memo.Reference -> QuoteInfoRow(
            title = stringResource(R.string.Zip321_Reference),
            value = memo.hex.shorten().hs(color = ComposeAppTheme.colors.leah),
            valueSecondary = stringResource(R.string.Zip321_ReferenceHint).hs,
        )

        is Zip321Memo.Binary -> QuoteInfoRow(
            title = stringResource(R.string.Zip321_DataMemo),
            value = stringResource(R.string.Zip321_DataMemoBytes, memo.size).hs(color = ComposeAppTheme.colors.leah),
            valueSecondary = "${memo.hexPrefix}…".hs,
        )
    }
}

@Composable
private fun cautions(request: Zip321Request): List<CautionViewItem> {
    val hasReference = request.payments.any { it.memoView is Zip321Memo.Reference || it.memoView is Zip321Memo.Binary }
    if (!hasReference) return emptyList()
    return listOf(
        CautionViewItem(
            title = stringResource(R.string.Zip321_ReferenceCautionTitle),
            text = stringResource(R.string.Zip321_ReferenceCaution),
            type = CautionViewItem.Type.Warning,
        )
    )
}

@Composable
private fun InvalidRequestScreen(navigation: HSNavigation, state: Zip321RequestViewModel.State.Invalid) {
    HSScaffold(
        title = stringResource(R.string.Zip321_Title),
        onBack = navigation::removeLastOrNull,
    ) {
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            VSpacer(12.dp)
            TextImportantError(
                modifier = Modifier,
                title = stringResource(R.string.Zip321_CannotPay),
                text = listOfNotNull(state.reason.getString(), state.detail).joinToString("\n\n"),
            )
        }
    }
}

private fun String.shorten(): String = if (length <= 20) this else "${take(10)}…${takeLast(8)}"
