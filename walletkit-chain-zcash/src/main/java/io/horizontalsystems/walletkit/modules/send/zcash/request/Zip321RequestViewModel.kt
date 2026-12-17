package io.horizontalsystems.walletkit.modules.send.zcash.request

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import cash.z.ecc.android.sdk.ext.convertZatoshiToZec
import cash.z.ecc.android.sdk.model.Proposal
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.TokenType
import io.horizontalsystems.walletkit.R
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.core.AppLogger
import io.horizontalsystems.walletkit.core.HSCaution
import io.horizontalsystems.walletkit.core.LocalizedException
import io.horizontalsystems.walletkit.core.adapters.zcash.ZcashAdapter
import io.horizontalsystems.walletkit.core.adapters.zcash.Zip321
import io.horizontalsystems.walletkit.core.adapters.zcash.Zip321Exception
import io.horizontalsystems.walletkit.core.adapters.zcash.Zip321Request
import io.horizontalsystems.walletkit.entities.CurrencyValue
import io.horizontalsystems.walletkit.entities.Wallet
import io.horizontalsystems.walletkit.modules.send.SendResult
import io.horizontalsystems.walletkit.modules.xrate.XRateService
import io.horizontalsystems.walletkit.ui.compose.TranslatableString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.net.UnknownHostException

/**
 * Pays a ZIP 321 payment request exactly as it is shown: the proposal is built from the same
 * parsed request the screen lists, so what the person confirms is what the wallet signs.
 */
class Zip321RequestViewModel(uri: String) : ViewModel() {
    private val logger = AppLogger("Zcash-Zip321")

    sealed class State {
        /** The request cannot be paid; [reason] says why, in words. */
        data class Invalid(val reason: TranslatableString, val detail: String?) : State()

        data class Ready(val request: Zip321Request, val wallet: Wallet) : State()
    }

    val state: State

    private val adapter: ZcashAdapter?

    var proposal by mutableStateOf<Proposal?>(null)
        private set
    var fee by mutableStateOf<BigDecimal?>(null)
        private set
    var proposalError by mutableStateOf<Throwable?>(null)
        private set
    var sendResult by mutableStateOf<SendResult?>(null)
        private set
    var coinRate by mutableStateOf<CurrencyValue?>(null)
        private set

    init {
        var rejected: State.Invalid? = null
        val parsed = try {
            Zip321.parse(uri)
        } catch (e: Zip321Exception) {
            rejected = invalid(e)
            null
        }
        val wallet = App.walletManager.activeWallets.firstOrNull {
            it.token.blockchainType == BlockchainType.Zcash && it.token.type == TokenType.Native
        }
        adapter = wallet?.let { App.adapterManager.getAdapterForWallet<ZcashAdapter>(it) }

        state = when {
            rejected != null || parsed == null -> rejected!!
            wallet == null -> State.Invalid(TranslatableString.ResString(R.string.Zip321_Error_NoZcashWallet), null)
            adapter == null -> State.Invalid(TranslatableString.ResString(R.string.Zip321_Error_WalletNotReady), null)
            else -> State.Ready(parsed, wallet)
        }

        (state as? State.Ready)?.let { ready ->
            val xRateService = XRateService(App.marketKit, App.currencyManager.baseCurrency)
            coinRate = xRateService.getRate(ready.wallet.coin.uid)
            viewModelScope.launch {
                xRateService.getRateFlow(ready.wallet.coin.uid).collect { coinRate = it }
            }
            viewModelScope.launch { propose(ready.request) }
        }
    }

    private fun invalid(e: Zip321Exception): State.Invalid {
        val text = when (e.reason) {
            Zip321Exception.Reason.Malformed -> R.string.Zip321_Error_Malformed
            Zip321Exception.Reason.Duplicate -> R.string.Zip321_Error_Malformed
            Zip321Exception.Reason.MissingAddress -> R.string.Zip321_Error_MissingAddress
            Zip321Exception.Reason.MissingAmount -> R.string.Zip321_Error_MissingAmount
            Zip321Exception.Reason.BadAmount -> R.string.Zip321_Error_BadAmount
            Zip321Exception.Reason.BadMemo -> R.string.Zip321_Error_BadMemo
            Zip321Exception.Reason.Unsupported -> R.string.Zip321_Error_Unsupported
        }
        return State.Invalid(TranslatableString.ResString(text), e.detail)
    }

    private suspend fun propose(request: Zip321Request) = withContext(Dispatchers.IO) {
        try {
            val built = adapter!!.createProposal(request)
            fee = built.totalFeeRequired().convertZatoshiToZec()
            proposal = built
        } catch (e: CancellationException) {
            throw e
        } catch (expected: Exception) {
            logger.warning("proposal failed", expected)
            proposalError = expected
        }
    }

    /** The failure has been shown; a later recomposition must not show it again. */
    fun onFailureShown() {
        if (sendResult is SendResult.Failed) sendResult = null
    }

    fun onClickSend() {
        val built = proposal ?: return
        // A request is paid once: a second tap while the first send runs does nothing
        if (sendResult == SendResult.Sending || sendResult is SendResult.Sent) return
        viewModelScope.launch(Dispatchers.IO) {
            val logger = logger.getScopedUnique()
            sendResult = SendResult.Sending
            sendResult = try {
                val hash = adapter!!.sendProposal(built)
                logger.info("success")
                SendResult.Sent(txHash = hash)
            } catch (e: CancellationException) {
                throw e
            } catch (expected: Exception) {
                logger.warning("failed", expected)
                failure(expected)
            }
        }
    }

    private fun failure(error: Throwable): SendResult.Failed {
        val submit = generateSequence(error) { it.cause }.filterIsInstance<ZcashAdapter.ZcashSubmitException>().firstOrNull()
        val caution = when {
            // The wallet may have paid: say so, so the person does not pay the request twice
            submit?.transactionHash != null || submit?.partlySent == true ->
                HSCaution(TranslatableString.ResString(R.string.Zip321_Error_MaybeSent))
            error is UnknownHostException -> HSCaution(TranslatableString.ResString(R.string.Hud_Text_NoInternet))
            error is LocalizedException -> HSCaution(TranslatableString.ResString(error.errorTextRes))
            else -> HSCaution(TranslatableString.PlainString(error.message ?: ""))
        }
        return SendResult.Failed(caution)
    }

    class Factory(private val uri: String) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = Zip321RequestViewModel(uri) as T
    }
}
