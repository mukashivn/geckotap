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
    val expiresAtMs: Long,
    val status: InvoiceStatus,
    val network: Network,
    val receipts: List<JournalReceipt> = emptyList(),
    /** Local cancel only: stops this device waiting. It does NOT revoke the invoice; a later payment can still land. */
    val cancelledLocally: Boolean = false,
)

data class ReceiveUiState(
    val busy: Boolean = false,
    val error: String? = null,
    val invoice: ActiveInvoice? = null,
)

class ReceiveViewModel(application: Application) : AndroidViewModel(application) {
    private val journal = PaymentJournal(FileJournalStorage(File(application.noBackupFilesDir, "journal.json")))
    private val _state = MutableStateFlow(ReceiveUiState())
    val state: StateFlow<ReceiveUiState> = _state.asStateFlow()
    private var pollJob: Job? = null

    fun defaultExpirySeconds(): Int = ReceiveModel.expirySeconds(journal.preferences())

    fun clearError() = _state.update { it.copy(error = null) }

    /** Creates the invoice on the Worker, stores it in the device journal, then starts showing the QR. */
    fun create(wallet: String, network: Network, amountText: String, recipient: String, label: String?) {
        if (_state.value.busy) return
        val amount = when (val a = ReceiveModel.parseAmountInput(amountText)) {
            is ReceiveModel.Amount.Valid -> a.atomic
            is ReceiveModel.Amount.Invalid -> return fail("Enter an amount between 0.01 and 20 USDC with at most 6 decimals.")
        }
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                val view = PocHttp.post(
                    "${PocHttp.WORKER}/v1/invoices",
                    ReceiveModel.createRequest(network, recipient, amount, label, null, defaultExpirySeconds()),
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

    private fun fail(msg: String) = _state.update { it.copy(busy = false, error = msg) }

    private fun JournalInvoice.toActive(qr: String) = ActiveInvoice(id, qr, amountAtomic, recipient, expiresAtMs, status, network)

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
        val stored = journal.invoice(wallet, inv.network, inv.id) ?: return
        val receipts = ReceiveModel.toJournalReceipts(r, stored)
        receipts.forEach { journal.upsertReceipt(it) }
        journal.upsertInvoice(stored.copy(status = status))
        _state.update { s -> s.copy(invoice = s.invoice?.takeIf { it.id == inv.id }?.copy(status = status, receipts = receipts) ?: s.invoice) }
    }

    private fun refreshLocalExpiry(inv: ActiveInvoice) {
        if (inv.status == InvoiceStatus.OPEN && System.currentTimeMillis() >= inv.expiresAtMs) {
            _state.update { s -> s.copy(invoice = s.invoice?.takeIf { it.id == inv.id }?.copy(status = InvoiceStatus.EXPIRED) ?: s.invoice) }
        }
    }

    fun stopPolling() { pollJob?.cancel(); pollJob = null }

    /** Local cancel: stop waiting on this device and leave the QR screen. The invoice is not revoked anywhere. */
    fun cancelLocally() {
        stopPolling()
        _state.update { it.copy(invoice = null) }
    }

    fun newRequest() = _state.update { ReceiveUiState() }

    private companion object {
        const val TAG = "GeckoTapReceive"
        const val POLL_INTERVAL_MS = 3_000L
    }
}
