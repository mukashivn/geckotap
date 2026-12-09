package com.android

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** One row of the "pay with" list. Estimates are informational; only the direct USDC path can be reviewed in this build. */
data class PayOption(
    val mint: String,
    val symbol: String,
    val decimals: Int,
    val direct: Boolean,
    val eligible: Boolean,
    val reasons: List<String>,
    val estimatedInput: String?,
    val balanceAtomic: Long?,
)

/** What the payer reviews: exact amount, merchant, fee, rent and ceiling. Everything shown here is re-checked before signing. */
data class ReviewData(
    val request: SolanaPay.TransferRequest,
    val invoiceId: String,
    val external: Boolean,
    val expiresAtMs: Long,
    val terms: ReviewModel.Terms,
    /** Priority fee (lamports) the wallet may add and the payer approved on this review. */
    val approvedPriorityFeeLamports: Long,
    val createsMerchantAta: Boolean,
    val walletFeeNotice: Boolean,
)

sealed interface PayStage {
    data object Input : PayStage
    data object Resolving : PayStage
    data class Request(
        val request: SolanaPay.TransferRequest,
        val external: Boolean,
        val expiresAtMs: Long,
        val options: List<PayOption>?,
        val optionsNote: String?,
        val attribution: String?,
    ) : PayStage
    data object Building : PayStage
    data class Review(val data: ReviewData, val notice: String?) : PayStage
    data class Working(val message: String) : PayStage
    data class Done(val signature: String, val status: InvoiceStatus?, val receipt: JournalReceipt?, val message: String, val explorerUrl: String) : PayStage
    data class Failed(val message: String, val canReview: Boolean) : PayStage
}

data class PayUiState(val stage: PayStage = PayStage.Input, val error: String? = null)

/** Opens the wallet once and gives the block a signer for the same session. Implemented by the activity-bound wallet layer. */
interface WalletSessions {
    suspend fun <T> withSigner(payer: String, block: suspend (WalletSigner) -> T): T
}

/** Payer flow for direct USDC payments: resolve link, review, sign-only wallet handoff, send, verify. */
class PayViewModel(application: Application) : AndroidViewModel(application) {
    private val journal = Journals.get(application)
    private val _state = MutableStateFlow(PayUiState())
    val state: StateFlow<PayUiState> = _state.asStateFlow()

    private class Resolved(val request: SolanaPay.TransferRequest, val invoiceId: String, val external: Boolean, val expiresAtMs: Long, val network: Network)
    private class Built(val verified: VerifiedPayment, val review: ReviewData)

    /** Raised inside the wallet session when the fresh build differs from what was approved. */
    private class ReReview(val fresh: ReviewData, val reason: String) : Exception(reason)
    private class NewReview(message: String) : Exception(message)

    private var resolved: Resolved? = null
    private var approved: ReviewData? = null

    /** Priority fee the payer accepted after a wallet changed it; applies to the next review only. */
    private var walletFee: Long? = null
    private var job: Job? = null

    private fun coordinator(network: Network) = PaymentCoordinator(PocRpcClient(rpcUrl(network)), SystemClock, PaymentCoordinator.DEFAULT_PRIORITY_CAP_LAMPORTS) { Log.i(TAG, it) }
    private fun rpcUrl(network: Network) = if (network == Network.MAINNET) PocHttp.MAINNET_RPC else PocHttp.DEVNET_RPC
    private fun netName(network: Network) = if (network == Network.MAINNET) "mainnet" else "devnet"
    private fun payNet(network: Network) = if (network == Network.MAINNET) SolanaPay.Network.MAINNET else SolanaPay.Network.DEVNET

    fun clearError() = _state.update { it.copy(error = null) }

    /** Back to the link entry. Local only: nothing was signed or sent. */
    fun reset() {
        job?.cancel(); job = null
        resolved = null; approved = null; walletFee = null
        _state.value = PayUiState()
    }

    /** Back from review to the request. Nothing was signed. */
    fun backToRequest(network: Network, payer: String?) {
        val r = resolved ?: return reset()
        approved = null; walletFee = null
        loadRequest(r, payer)
    }

    // --- 1. link -> request ---------------------------------------------------------------------------------------

    fun submitLink(text: String, network: Network, payer: String?) {
        if (_state.value.stage == PayStage.Resolving) return
        val req = when (val p = PayLink.parse(text, network)) {
            is PayLink.Result.Valid -> p.request
            is PayLink.Result.Invalid -> return _state.update { it.copy(error = p.message) }
        }
        _state.value = PayUiState(PayStage.Resolving)
        job = viewModelScope.launch {
            try {
                val view = PocHttp.post("${PocHttp.WORKER}/v1/invoices/resolve", JSONObject().put("network", netName(network)).put("uri", text.trim()))
                // The server may normalize nothing: the terms it stores must equal what the link said.
                check(
                    view.getString("recipient") == req.recipient && view.getString("mint") == req.mint &&
                        view.getString("amountAtomic").toLong() == req.amountAtomic && view.getString("reference") == req.reference &&
                        view.getString("network") == netName(network),
                ) { "Worker returned different terms" }
                check(view.getString("status") == "OPEN") { "invoice ${view.getString("status")}" }
                val expiresAt = java.time.Instant.parse(view.getString("expiresAt")).toEpochMilli()
                val r = Resolved(req, view.getString("id"), view.optString("origin", "native") == "external", expiresAt, network)
                if (System.currentTimeMillis() >= expiresAt) return@launch failToInput("This payment request has expired.")
                resolved = r
                loadRequest(r, payer)
            } catch (e: CancellationException) {
                throw e
            } catch (e: PocHttp.HttpException) {
                failToInput(httpMessage(e))
            } catch (e: Exception) {
                Log.i(TAG, "resolve failed: ${e::class.simpleName}: ${e.message}")
                failToInput("Could not open this payment request. Check your connection and try again.")
            }
        }
    }

    private fun httpMessage(e: PocHttp.HttpException): String = when {
        e.status == 409 && e.body.contains("TERMS_MISMATCH") -> "This reference was already used with different terms. Ask the merchant for a new request."
        e.status == 409 && e.body.contains("INVOICE_EXPIRED") -> "This payment request has expired."
        e.status == 409 && e.body.contains("INVOICE_NOT_OPEN") -> "This payment request is no longer open."
        e.status == 403 -> "This network is not enabled."
        e.status == 400 -> "The server did not accept this link."
        else -> "Server unavailable (HTTP ${e.status}). Try again."
    }

    private fun failToInput(message: String) { resolved = null; _state.value = PayUiState(PayStage.Input, message) }

    /** Shows the request and, best effort, the options list (estimates work without a wallet). */
    private fun loadRequest(r: Resolved, payer: String?) {
        val base = PayStage.Request(r.request, r.external, r.expiresAtMs, null, null, null)
        _state.value = PayUiState(base)
        job = viewModelScope.launch {
            val stage = try {
                val body = JSONObject().put("invoiceId", r.invoiceId)
                payer?.let { body.put("payer", it) }
                val res = PocHttp.post("${PocHttp.WORKER}/v1/options", body)
                val arr = res.getJSONArray("options")
                val options = (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    PayOption(
                        o.getString("mint"), o.getString("symbol"), o.getInt("decimals"), o.getString("path") == "direct", o.getBoolean("eligible"),
                        o.getJSONArray("reasons").let { a -> List(a.length()) { a.getString(it) } },
                        if (o.isNull("estimatedInput")) null else o.getString("estimatedInput"),
                        if (o.isNull("payerBalanceAtomic")) null else o.getString("payerBalanceAtomic").toLongOrNull(),
                    )
                }
                val attribution = res.optJSONObject("attribution")?.let { "${it.getString("text")} (${it.getString("url")})" }
                base.copy(options = options, attribution = attribution)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i(TAG, "options unavailable: ${e::class.simpleName}")
                base.copy(optionsNote = "Market estimates are unavailable. You can still pay in USDC.")
            }
            _state.update { if (it.stage is PayStage.Request) it.copy(stage = stage) else it }
        }
    }

    // --- 2. request -> review -------------------------------------------------------------------------------------

    fun review(payer: String, network: Network) {
        if (_state.value.stage !is PayStage.Request) return
        startReview(payer, network)
    }

    /**
     * After a failure. When the wallet changed the network fee, rebuild straight to a new review that shows that fee
     * (the accepted fee must survive; going through the request screen would drop it). Otherwise back to the request.
     */
    fun reviewAgain(payer: String, network: Network) {
        if (walletFee != null && resolved != null) startReview(payer, network) else backToRequest(network, payer)
    }

    private fun startReview(payer: String, network: Network) {
        val r = resolved ?: return
        _state.update { it.copy(stage = PayStage.Building, error = null) }
        job = viewModelScope.launch {
            try {
                val built = buildVerified(r, payer, network)
                approved = built.review
                saveInvoice(r, payer)
                val notice = if (built.review.walletFeeNotice) "Your wallet adds its own network fee. It is included below." else null
                _state.value = PayUiState(PayStage.Review(built.review, notice))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i(TAG, "review failed: ${e::class.simpleName}: ${e.message}")
                _state.value = PayUiState(PayStage.Failed(reviewFailure(e), canReview = true))
            }
        }
    }

    private fun reviewFailure(e: Exception): String = when {
        e is PocHttp.HttpException -> httpMessage(e)
        e is SimulationUnavailableException -> "Could not independently check the payment. Nothing was signed. Try again."
        e is PaymentVerifier.VerificationException -> "The payment transaction did not match the request, so it was blocked. Nothing was signed."
        else -> "Could not prepare the payment. Nothing was signed. Try again."
    }

    private fun saveInvoice(r: Resolved, payer: String) {
        val now = System.currentTimeMillis()
        journal.upsertInvoice(
            JournalInvoice(
                id = r.invoiceId, wallet = payer, network = r.network, direction = Direction.PAID, recipient = r.request.recipient, mint = r.request.mint,
                amountAtomic = r.request.amountAtomic, reference = r.request.reference, label = r.request.label, memo = r.request.memo,
                createdAtMs = now, expiresAtMs = r.expiresAtMs, status = InvoiceStatus.OPEN, external = r.external,
            ),
        )
    }

    /** Worker build + local verification + independent phone-RPC simulation. Throws when anything is off. */
    private suspend fun buildVerified(r: Resolved, payer: String, network: Network): Built {
        val built = PocHttp.post(
            "${PocHttp.WORKER}/v1/payments/build",
            JSONObject().put("invoiceId", r.invoiceId).put("payer", payer).put("inputMint", r.request.mint),
        )
        val summary = built.getJSONObject("reviewSummary")
        check(summary.getString("invoiceId") == r.invoiceId) { "Worker built a different invoice" }
        val wb = WorkerBuild(
            android.util.Base64.decode(built.getString("transactionBase64"), android.util.Base64.NO_WRAP),
            built.getString("lastValidBlockHeight").toLong(), summary.getBoolean("merchantAtaExists"), r.invoiceId,
        )
        val v = coordinator(network).verify(wb, r.request, payer, null)
        val rent = ReviewModel.rentFor(v.createsMerchantAta, summary.getLong("ataRentLamports"))
        val priority = walletFee ?: v.priorityFeeLamports
        val terms = ReviewModel.Terms(
            recipient = r.request.recipient, mint = r.request.mint, amountAtomic = r.request.amountAtomic, inputMint = r.request.mint,
            maxInAtomic = null, feeLamports = PaymentVerifier.BASE_FEE_LAMPORTS + priority, rentLamports = rent,
        )
        return Built(v, ReviewData(r.request, r.invoiceId, r.external, r.expiresAtMs, terms, priority, v.createsMerchantAta, walletFee != null))
    }

    // --- 3. approve: sign-only wallet handoff, send, verify -------------------------------------------------------

    fun approve(sessions: WalletSessions, payer: String, network: Network) {
        val r = resolved ?: return
        val data = approved ?: return
        if (_state.value.stage !is PayStage.Review) return
        approved = null // a second tap cannot start a second signing
        _state.value = PayUiState(PayStage.Working("Opening your wallet…"))
        job = viewModelScope.launch {
            val coordinator = coordinator(network)
            var attempt: JournalAttempt? = null
            try {
                val (verified, signed, att) = sessions.withSigner(payer) { signer ->
                    var extra = 0
                    while (true) {
                        if (System.currentTimeMillis() >= r.expiresAtMs) throw NewReview("This request expired before it was signed. Nothing was signed.")
                        _state.value = PayUiState(PayStage.Working("Checking the payment…"))
                        val fresh = buildVerified(r, payer, network)
                        // Zero tolerance: anything different from the review (fee, rent, recipient, amount, ceiling) goes back to the payer.
                        if (ReviewModel.requiresReReview(data.terms, fresh.review.terms)) throw ReReview(fresh.review, "The payment details changed.")
                        val now = System.currentTimeMillis()
                        val a = JournalAttempt(
                            id = UUID.randomUUID().toString(), invoiceId = r.invoiceId, wallet = payer, network = network, inputMint = r.request.mint,
                            inputDecimals = ReviewModel.DECIMALS, estimatedInAtomic = r.request.amountAtomic, maxInAtomic = r.request.amountAtomic,
                            feeLamports = fresh.review.terms.feeLamports, rentLamports = fresh.review.terms.rentLamports,
                            blockhash = PaymentVerifier.base58Encode(MessageDecoder.decode(V0Message.parseTransaction(fresh.verified.unsignedTx).message).recentBlockhash),
                            lastValidBlockHeight = fresh.verified.lastValidBlockHeight, signature = null, state = AttemptState.SIGNING, createdAtMs = now, updatedAtMs = now,
                        )
                        journal.upsertAttempt(a)
                        attempt = a
                        _state.value = PayUiState(PayStage.Working("Approve in your wallet…"))
                        val signedNow = coordinator.sign(fresh.verified, signer, 0L, data.approvedPriorityFeeLamports)
                        // Signature is durable BEFORE anything is sent, so a crash cannot lose track of a possibly-sent payment.
                        val withSig = a.copy(signature = signedNow.signature, updatedAtMs = System.currentTimeMillis())
                        journal.upsertAttempt(withSig)
                        attempt = withSig
                        val left = coordinator.blocksLeft(fresh.verified.lastValidBlockHeight)
                        when (ReviewModel.nextAfterDelay(System.currentTimeMillis() >= r.expiresAtMs, ReviewModel.isStale(left), ReviewModel.SendState.NOT_SENT, extra)) {
                            ReviewModel.Next.PROCEED -> return@withSigner Triple(fresh.verified, signedNow, withSig)
                            ReviewModel.Next.REBUILD -> {
                                journal.upsertAttempt(withSig.copy(state = AttemptState.REJECTED, updatedAtMs = System.currentTimeMillis()))
                                extra++
                                _state.value = PayUiState(PayStage.Working("Signature expired while waiting (not sent). Please approve again."))
                            }
                            else -> {
                                journal.upsertAttempt(withSig.copy(state = AttemptState.REJECTED, updatedAtMs = System.currentTimeMillis()))
                                throw NewReview("The signature expired before sending. Nothing was sent.")
                            }
                        }
                    }
                    @Suppress("UNREACHABLE_CODE") error("unreachable")
                }
                attempt = att
                sendAndVerify(coordinator, verified, signed, att, r, payer, network)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ReReview) {
                markRejected(attempt)
                walletFee = null
                approved = e.fresh
                _state.value = PayUiState(PayStage.Review(e.fresh, "${e.reason} Review the new details before paying."))
            } catch (e: NewReview) {
                markRejected(attempt)
                _state.value = PayUiState(PayStage.Failed(e.message ?: "Review again.", canReview = System.currentTimeMillis() < r.expiresAtMs))
            } catch (e: PaymentVerifier.FeeChangedException) {
                markRejected(attempt)
                // The wallet set a network fee different from the reviewed one. Signed bytes are dropped; the payer must see the new fee.
                walletFee = e.observedLamports
                val total = PaymentVerifier.BASE_FEE_LAMPORTS + e.observedLamports
                _state.value = PayUiState(PayStage.Failed("Your wallet set a different network fee (${ReviewModel.lamportsToSol(total)} SOL in total). Nothing was sent. Review again to see and accept it.", canReview = true))
            } catch (e: PaymentVerifier.VerificationException) {
                markRejected(attempt)
                _state.value = PayUiState(PayStage.Failed("The signed transaction did not match what you approved, so it was not sent.", canReview = true))
            } catch (e: Exception) {
                Log.i(TAG, "approve failed: ${e::class.simpleName}: ${e.message}")
                markRejected(attempt)
                _state.value = PayUiState(PayStage.Failed(approveFailure(e), canReview = true))
            }
        }
    }

    private fun approveFailure(e: Exception): String = when {
        e is SimulationUnavailableException -> "Could not independently check the payment. Nothing was signed."
        e is com.solanamobile.seekerconnect.SeekerConnectException -> "The wallet did not sign (${e.code}). Nothing was sent."
        else -> "The payment was not completed. Nothing was sent."
    }

    /** Only an attempt that never reached send may be marked rejected; a sent or unknown one is left for lookup. */
    private fun markRejected(a: JournalAttempt?) {
        if (a == null || a.state != AttemptState.SIGNING) return
        runCatching { journal.upsertAttempt(a.copy(state = AttemptState.REJECTED, updatedAtMs = System.currentTimeMillis())) }
    }

    private suspend fun sendAndVerify(
        coordinator: PaymentCoordinator, v: VerifiedPayment, signed: SignedPayment, attempt: JournalAttempt, r: Resolved, payer: String, network: Network,
    ) {
        _state.value = PayUiState(PayStage.Working("Sending…"))
        var current = attempt
        try {
            coordinator.send(signed, v.lastValidBlockHeight)
            current = current.copy(state = AttemptState.SUBMITTED, updatedAtMs = System.currentTimeMillis()).also { journal.upsertAttempt(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: BlockhashExpiredException) {
            // The blockhash cannot land any more: nothing was accepted by the network.
            journal.upsertAttempt(current.copy(state = AttemptState.FAILED, updatedAtMs = System.currentTimeMillis()))
            return _state.update { PayUiState(PayStage.Failed("The payment expired before it reached the network. No funds were spent.", canReview = System.currentTimeMillis() < r.expiresAtMs)) }
        } catch (e: Exception) {
            // Outcome unknown: from here only a lookup is allowed. Never re-sign, never rebuild.
            Log.i(TAG, "send outcome unknown: ${e::class.simpleName}: ${e.message}")
            current = current.copy(state = AttemptState.UNKNOWN, updatedAtMs = System.currentTimeMillis()).also { journal.upsertAttempt(it) }
        }
        track(current, r.invoiceId, payer, network)
    }

    // --- 4. lookup + verification --------------------------------------------------------------------------------

    /** Resume after the app returns to the foreground: sent or unknown attempts continue to verification (never re-sign). */
    fun resume(payer: String, network: Network) {
        if (job?.isActive == true) return
        val stage = _state.value.stage
        if (stage !is PayStage.Input && stage !is PayStage.Working) return
        val a = journal.unresolvedAttempts(payer, network).firstOrNull { it.invoiceId.isNotEmpty() && it.signature != null } ?: return
        _state.value = PayUiState(PayStage.Working("Checking your payment…"))
        job = viewModelScope.launch {
            try { track(a, a.invoiceId, payer, network) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                Log.i(TAG, "resume failed: ${e::class.simpleName}")
                _state.value = PayUiState(PayStage.Failed("Could not check your payment yet. It will be checked again when you return.", canReview = false))
            }
        }
    }

    fun stop() { job?.cancel(); job = null }

    private suspend fun track(attempt: JournalAttempt, invoiceId: String, payer: String, network: Network) {
        val sig = checkNotNull(attempt.signature)
        val explorer = "https://explorer.solana.com/tx/$sig${if (network == Network.MAINNET) "" else "?cluster=devnet"}"
        _state.value = PayUiState(PayStage.Working("Waiting for the network…"))
        when (val landing = awaitLanding(sig, attempt.lastValidBlockHeight, network)) {
            Landing.FAILED_ONCHAIN -> {
                journal.upsertAttempt(attempt.copy(state = AttemptState.FAILED, updatedAtMs = System.currentTimeMillis()))
                return _state.update { PayUiState(PayStage.Failed("The transaction failed on the network. The merchant was not paid.", canReview = false)) }
            }
            Landing.EXPIRED -> {
                journal.upsertAttempt(attempt.copy(state = AttemptState.FAILED, updatedAtMs = System.currentTimeMillis()))
                return _state.update { PayUiState(PayStage.Failed("The payment did not reach the network before it expired. No funds were spent.", canReview = false)) }
            }
            Landing.UNKNOWN -> {
                // Still pending or lookup unavailable: stay unresolved so it is checked again on the next foreground.
                return _state.update { PayUiState(PayStage.Done(sig, null, null, "Payment sent. Still waiting for confirmation. Open the app again to check.", explorer)) }
            }
            Landing.LANDED -> Unit
        }
        verifyLoop(attempt, invoiceId, sig, payer, network, explorer)
    }

    private enum class Landing { LANDED, FAILED_ONCHAIN, EXPIRED, UNKNOWN }

    private suspend fun awaitLanding(sig: String, lastValid: Long?, network: Network): Landing {
        repeat(LOOKUP_TRIES) {
            try {
                val v = (PocHttp.rpc("getSignatureStatuses", JSONArray().put(JSONArray().put(sig)).put(JSONObject().put("searchTransactionHistory", true)), rpcUrl(network)) as JSONObject).getJSONArray("value")
                if (!v.isNull(0)) {
                    val st = v.getJSONObject(0)
                    if (!st.isNull("err")) return Landing.FAILED_ONCHAIN
                    val c = st.optString("confirmationStatus")
                    if (c == "confirmed" || c == "finalized") return Landing.LANDED
                } else if (lastValid != null) {
                    val h = (PocHttp.rpc("getBlockHeight", JSONArray().put(JSONObject().put("commitment", "confirmed")), rpcUrl(network)) as Number).toLong()
                    if (h > lastValid) return Landing.EXPIRED
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i(TAG, "lookup retry: ${e::class.simpleName}")
            }
            delay(1_000)
        }
        return Landing.UNKNOWN
    }

    private suspend fun verifyLoop(attempt: JournalAttempt, invoiceId: String, sig: String, payer: String, network: Network, explorer: String) {
        val inv = journal.invoice(payer, network, invoiceId)
        var last: JournalReceipt? = null
        var status: InvoiceStatus? = null
        for (i in 0 until VERIFY_TRIES) {
            try {
                val r = PocHttp.post("${PocHttp.WORKER}/v1/payments/verify", JSONObject().put("invoiceId", invoiceId).put("signature", sig))
                if ((r.optJSONArray("rejected")?.length() ?: 0) > 0) {
                    journal.upsertAttempt(attempt.copy(state = AttemptState.FAILED, updatedAtMs = System.currentTimeMillis()))
                    return _state.update { PayUiState(PayStage.Failed("The server could not confirm this payment for the request. Keep the receipt link and contact the merchant.", canReview = false)) }
                }
                if (inv != null) {
                    val own = ReceiveModel.toJournalReceipts(r, inv).firstOrNull { it.signature == sig }
                    if (own != null) {
                        val receipt = own.copy(payer = payer, debitAtomic = inv.amountAtomic, debitMint = inv.mint)
                        journal.upsertReceipt(receipt)
                        status = ReceiveModel.statusOf(r)
                        if (status != null) journal.upsertInvoice(inv.copy(status = status))
                        journal.upsertAttempt(attempt.copy(state = AttemptState.VERIFIED, updatedAtMs = System.currentTimeMillis()))
                        last = receipt
                        _state.value = PayUiState(PayStage.Done(sig, status, receipt, doneMessage(receipt), explorer))
                        if (receipt.commitment == Commitment.FINALIZED) return
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i(TAG, "verify retry: ${e::class.simpleName}")
            }
            delay(2_000)
        }
        if (last == null) _state.value = PayUiState(PayStage.Done(sig, null, null, "Payment sent. Verification is still pending. Open the app again to check.", explorer))
    }

    private fun doneMessage(r: JournalReceipt) =
        if (r.commitment == Commitment.FINALIZED) "Payment finalized. The merchant received exactly ${ReviewModel.display(r.merchantCreditAtomic)} USDC."
        else "Payment confirmed. The merchant received exactly ${ReviewModel.display(r.merchantCreditAtomic)} USDC. Finalizing…"

    private companion object {
        const val TAG = "GeckoTapPay"
        const val LOOKUP_TRIES = 60
        const val VERIFY_TRIES = 45
    }
}
