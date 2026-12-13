package com.android

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

/** Invoice shown on the QR screen. Terms are exactly what the Worker returned and the journal stored. */
data class ActiveInvoice(
    val id: String,
    val qr: String,
    val amountAtomic: Long,
    val recipient: String,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val status: InvoiceStatus,
    val network: Network,
    val receipts: List<JournalReceipt> = emptyList(),
    /** Local cancel only: stops this device waiting. It does NOT revoke the invoice; a later payment can still land. */
    val cancelledLocally: Boolean = false,
    /** Worker hint: the payer pressed Cancel before sending (ISO time). Not a status: the invoice stays OPEN and can still be paid. */
    val payerDeclinedAt: String? = null,
    /** The merchant tapped "Show QR again" for this decline; a newer decline shows the screen again. */
    val declineDismissedAt: String? = null,
    /** Feature 002: fiat price this invoice was derived from (informational). */
    val fiat: JournalFiat? = null,
) {
    val showPayerCancelled: Boolean
        get() = status == InvoiceStatus.OPEN && !cancelledLocally && payerDeclinedAt != null && payerDeclinedAt != declineDismissedAt
}

data class ReceiveUiState(
    val busy: Boolean = false,
    val error: String? = null,
    val invoice: ActiveInvoice? = null,
    val usdcAccountFound: Boolean? = null,
    /** Feature 002: latest CoinGecko USDC price in the merchant's pricing currency (null = USDC pricing or not loaded). */
    val quote: FiatPricing.Quote? = null,
    val quoteLoading: Boolean = false,
    /** Rate could not be loaded or is too old: no fiat-priced invoice can be created (FR-006). */
    val quoteError: String? = null,
    /** Worker priced the fiat amount differently than the preview (rate moved). Merchant must confirm the new USDC amount. */
    val rateChanged: String? = null,
)

class ReceiveViewModel(application: Application) : AndroidViewModel(application) {
    private val journal = Journals.get(application)
    private val _state = MutableStateFlow(ReceiveUiState())
    val state: StateFlow<ReceiveUiState> = _state.asStateFlow()
    private var pollJob: Job? = null
    private var ataCheckJob: Job? = null
    private var quoteJob: Job? = null

    fun defaultExpirySeconds(): Int = ReceiveModel.expirySeconds(journal.preferences())

    fun clearError() = _state.update { it.copy(error = null) }

    /** Best-effort read-only check for recipient's USDC token account (W11 vs W16). Null when unknown. */
    fun checkUsdcAccount(recipient: String?, network: Network) {
        ataCheckJob?.cancel()
        if (recipient == null || !SolanaPay.isPubkey(recipient)) {
            _state.update { it.copy(usdcAccountFound = null) }
            return
        }
        val solNet = if (network == Network.MAINNET) SolanaPay.Network.MAINNET else SolanaPay.Network.DEVNET
        val mint = SolanaPay.USDC.getValue(solNet).mint
        val rpcUrl = if (network == Network.MAINNET) PocHttp.MAINNET_RPC else PocHttp.DEVNET_RPC
        ataCheckJob = viewModelScope.launch {
            val found = runCatching {
                val ata = PaymentVerifier.associatedTokenAddress(recipient, mint)
                val acc = PocRpcClient(rpcUrl).accounts(listOf(ata)).firstOrNull()
                acc != null && acc.owner == PaymentVerifier.TOKEN_PROGRAM
            }.getOrNull()
            _state.update { it.copy(usdcAccountFound = found) }
        }
    }

    /** Entry point from the Receive screen: USDC entry keeps the 1.0 path (+ reference fiat in [currency]); fiat entry converts first. */
    fun submit(wallet: String, network: Network, currency: FiatPricing.Currency, fiatEntry: Boolean, amountText: String, recipient: String, label: String?) =
        if (fiatEntry && currency.isFiat) createFiat(wallet, network, amountText, recipient, label) else create(wallet, network, amountText, recipient, label, currency.takeIf { it.isFiat })

    /**
     * Creates the invoice on the Worker, stores it in the device journal, then starts showing the QR. [reference] asks the Worker
     * to attach the fiat value of the USDC amount (FR-015, best effort: the invoice is created even without a rate).
     */
    fun create(wallet: String, network: Network, amountText: String, recipient: String, label: String?, reference: FiatPricing.Currency? = null) {
        if (_state.value.busy) return
        val amount = when (val a = ReceiveModel.parseAmountInput(amountText)) {
            is ReceiveModel.Amount.Valid -> a.atomic
            is ReceiveModel.Amount.Invalid -> return fail("Enter an amount of at least 0.01 USDC with at most 6 decimals.")
        }
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                val view = PocHttp.post(
                    "${PocHttp.WORKER}/v1/invoices",
                    ReceiveModel.createRequest(network, recipient, amount, label, null, defaultExpirySeconds(), reference = reference),
                )
                val inv = ReceiveModel.toJournalInvoice(view, wallet)
                // The QR must encode exactly what was asked for; refuse anything else.
                check(inv.amountAtomic == amount && inv.recipient == recipient && inv.network == network) { "Worker returned different terms" }
                journal.upsertInvoice(inv)
                _state.update { it.copy(busy = false, invoice = inv.toActive(view.getString("qr"))) }
                startPolling(wallet)
            } catch (e: PocHttp.HttpException) {
                fail(if (e.status == 400) "The server rejected these terms." else "Server unavailable (HTTP ${e.status}). Try again.")
            } catch (e: Exception) {
                Log.i(TAG, "create failed: ${e::class.simpleName}")
                fail("Could not create the request. Check your connection and try again.")
            }
        }
    }

    /** Feature 002: load the CoinGecko USDC price in [c] from the Worker. No-op for USDC pricing. */
    fun refreshQuote(c: FiatPricing.Currency) {
        quoteJob?.cancel()
        if (!c.isFiat) { _state.update { it.copy(quote = null, quoteLoading = false, quoteError = null) }; return }
        _state.update { it.copy(quoteLoading = true, quoteError = null, quote = it.quote?.takeIf { q -> q.currency == c }) }
        quoteJob = viewModelScope.launch {
            try {
                val q = FiatPricing.parseQuote(PocHttp.get("${PocHttp.WORKER}/v1/fiat/rate?currency=${c.name}"), c)
                _state.update { it.copy(quote = q, quoteLoading = false, quoteError = if (q.usable(System.currentTimeMillis())) null else STALE_MSG) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i(TAG, "fiat rate failed: ${e::class.simpleName}")
                _state.update { it.copy(quote = null, quoteLoading = false, quoteError = UNAVAILABLE_MSG) }
            }
        }
    }

    fun clearRateChanged() = _state.update { it.copy(rateChanged = null) }

    /**
     * Feature 002: creates a fiat-priced invoice. [expectedAtomic] is the USDC amount the merchant saw; the Worker recomputes it from
     * its own fresh rate and refuses (409) if it differs, so the merchant never gets a silently repriced QR.
     */
    fun createFiat(wallet: String, network: Network, fiatText: String, recipient: String, label: String?) {
        if (_state.value.busy) return
        val q = _state.value.quote ?: return fail(UNAVAILABLE_MSG)
        if (!q.usable(System.currentTimeMillis())) return fail(STALE_MSG)
        val fa = ReceiveModel.fiatAmount(fiatText, q, network) as? ReceiveModel.FiatAmount.Valid ?: return fail("Enter a price inside the allowed range.")
        _state.update { it.copy(busy = true, error = null, rateChanged = null) }
        viewModelScope.launch {
            try {
                val view = PocHttp.post(
                    "${PocHttp.WORKER}/v1/invoices",
                    ReceiveModel.createRequest(network, recipient, fa.atomic, label, null, defaultExpirySeconds(), q.currency to fa.amountMinor),
                )
                val inv = ReceiveModel.toJournalInvoice(view, wallet)
                check(inv.amountAtomic == fa.atomic && inv.recipient == recipient && inv.network == network) { "Worker returned different terms" }
                check(inv.fiat?.currency == q.currency.name && inv.fiat.amountMinor == fa.amountMinor) { "Worker returned a different fiat price" }
                journal.upsertInvoice(inv)
                _state.update { it.copy(busy = false, invoice = inv.toActive(view.getString("qr"))) }
                startPolling(wallet)
            } catch (e: PocHttp.HttpException) {
                when {
                    e.status == 409 && e.body.contains("FIAT_RATE_CHANGED") -> {
                        _state.update { it.copy(busy = false, rateChanged = "The CoinGecko rate moved. Check the new USDC amount, then create the QR again.") }
                        refreshQuote(q.currency)
                    }
                    e.status == 503 && e.body.contains("FIAT_RATE_UNAVAILABLE") -> { fail(STALE_MSG); refreshQuote(q.currency) }
                    e.status == 400 && e.body.contains("AMOUNT_LIMIT") -> fail("The backend refused this amount (outside its allowed USDC range).")
                    e.status == 400 -> fail("The server rejected these terms.")
                    else -> fail("Server unavailable (HTTP ${e.status}). Try again.")
                }
            } catch (e: Exception) {
                Log.i(TAG, "create fiat failed: ${e::class.simpleName}")
                fail("Could not create the request. Check your connection and try again.")
            }
        }
    }

    private fun fail(msg: String) = _state.update { it.copy(busy = false, error = msg) }

    private fun JournalInvoice.toActive(qr: String) = ActiveInvoice(id, qr, amountAtomic, recipient, createdAtMs, expiresAtMs, status, network, fiat = fiat)

    /** Verification loop; call again on every foreground return (the loop is cancelled when the screen stops). */
    fun startPolling(wallet: String) {
        val current = _state.value.invoice ?: return
        if (current.cancelledLocally) return
        pollJob?.cancel()
        pollJob = viewModelScope.launch {
            while (true) {
                val inv = _state.value.invoice ?: return@launch
                if (inv.cancelledLocally || !ReceiveModel.shouldPoll(inv.status, inv.expiresAtMs, System.currentTimeMillis())) {
                    refreshLocalExpiry(inv)
                    return@launch
                }
                try {
                    val r = PocHttp.post("${PocHttp.WORKER}/v1/payments/verify", JSONObject().put("invoiceId", inv.id))
                    applyVerify(wallet, inv, r)
                } catch (e: Exception) {
                    Log.i(TAG, "verify retry: ${e::class.simpleName}") // transient: keep waiting, never mark paid on error
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private fun applyVerify(wallet: String, inv: ActiveInvoice, r: JSONObject) {
        val status = ReceiveModel.statusOf(r) ?: return
        val declinedAt = if (r.isNull("payerDeclinedAt")) null else r.optString("payerDeclinedAt").takeIf { it.isNotBlank() }
        if (declinedAt != inv.payerDeclinedAt) Log.i(TAG, "payer decline hint: ${declinedAt ?: "cleared"} status=$status")
        val stored = journal.invoice(wallet, inv.network, inv.id) ?: return
        val receipts = ReceiveModel.toJournalReceipts(r, stored)
        receipts.forEach { journal.upsertReceipt(it) }
        journal.upsertInvoice(stored.copy(status = status))
        _state.update { s -> s.copy(invoice = s.invoice?.takeIf { it.id == inv.id }?.copy(status = status, receipts = receipts, payerDeclinedAt = declinedAt) ?: s.invoice) }
    }

    /** "Show QR again" after a payer cancel: back to waiting; polling never stopped. */
    fun dismissPayerCancelled() {
        Log.i(TAG, "payer cancelled screen dismissed: showing QR again")
        _state.update { s -> s.copy(invoice = s.invoice?.let { it.copy(declineDismissedAt = it.payerDeclinedAt) }) }
    }

    private fun refreshLocalExpiry(inv: ActiveInvoice) {
        if (inv.status == InvoiceStatus.OPEN && System.currentTimeMillis() >= inv.expiresAtMs) {
            _state.update { s -> s.copy(invoice = s.invoice?.takeIf { it.id == inv.id }?.copy(status = InvoiceStatus.EXPIRED) ?: s.invoice) }
        }
    }

    /** One-shot read-only lookup for a finalized receipt missing fee enrichment. Never signs or creates a tx. */
    suspend fun refreshReceiptIfNeeded(entry: HistoryModel.HistoryEntry): HistoryModel.HistoryEntry? {
        val rec = entry.primaryReceipt ?: return null
        if (!ReceiveModel.needsEnrichment(rec)) return null
        val r = try {
            PocHttp.post(
                "${PocHttp.WORKER}/v1/payments/verify",
                JSONObject().put("invoiceId", entry.invoice.id).put("signature", rec.signature),
            )
        } catch (e: Exception) {
            Log.i(TAG, "receipt refresh skipped: ${e::class.simpleName}")
            return null
        }
        val stored = journal.invoice(entry.invoice.wallet, entry.invoice.network, entry.invoice.id) ?: return null
        val receipts = ReceiveModel.toJournalReceipts(r, stored)
        receipts.forEach { journal.upsertReceipt(it) }
        ReceiveModel.statusOf(r)?.let { st -> journal.upsertInvoice(stored.copy(status = st)) }
        return HistoryModel.findEntry(journal, stored.wallet, stored.network, stored.direction, stored.id)
    }

    fun stopPolling() { pollJob?.cancel(); pollJob = null }

    /** Local cancel: stops waiting on this phone and shows the local-cancel confirmation (W1C). Not a revocation. */
    fun cancelLocally() {
        stopPolling()
        _state.update { s -> s.copy(invoice = s.invoice?.copy(cancelledLocally = true)) }
    }

    fun newRequest() = _state.update { ReceiveUiState(quote = it.quote, quoteError = it.quoteError) }

    private companion object {
        const val TAG = "GeckoTapReceive"
        const val POLL_INTERVAL_MS = 3_000L
        const val UNAVAILABLE_MSG = "CoinGecko rate unavailable. Try again, or switch to USDC above."
        const val STALE_MSG = "CoinGecko rate is older than 5 minutes. Refresh the rate before creating a priced request."
    }
}
