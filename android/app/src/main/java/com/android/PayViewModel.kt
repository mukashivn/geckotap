package com.android

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** One row of the "pay with" list. Only rows with known cost may be marked cheapest; live swap stays gated cleanly. */
data class PayOption(
    val mint: String,
    val symbol: String,
    val decimals: Int,
    val direct: Boolean,
    val eligible: Boolean,
    val reasons: List<String>,
    val estimatedInput: String?,
    val balanceAtomic: Long?,
    val flags: List<String> = emptyList(),
    val effectiveCostUsd: String? = null,
    val cheapest: Boolean = false,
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
    val inputSymbol: String = "USDC",
    val inputDecimals: Int = ReviewModel.DECIMALS,
    val estimatedInputAtomic: Long = terms.amountAtomic,
    val leftoverAtomic: Long? = null,
    val route: List<String> = emptyList(),
    val quoteValidUntilMs: Long = expiresAtMs,
    val temporaryRentLamports: Long = 0,
    /** Verified on-chain route identity (Jupiter route plan + resolved accounts); labels above are display only. */
    val routeFingerprint: String? = null,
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
        val marketAgeSec: Long? = null,
        val marketStale: Boolean = false,
        /** Feature 002: merchant's fiat price (informational; the payer always pays the USDC amount). */
        val fiat: JournalFiat? = null,
    ) : PayStage
    data object Building : PayStage
    data class Review(val data: ReviewData, val notice: String?) : PayStage
    data class Working(val message: String, val chainPhase: ReviewModel.ChainPhase? = null) : PayStage
    data class Done(val signature: String, val status: InvoiceStatus?, val receipt: JournalReceipt?, val message: String, val explorerUrl: String, val network: Network = Network.DEVNET, val fiat: JournalFiat? = null) : PayStage
    /** Payment may be on the network: the payer is told not to pay again and only read-only checks run (FR-017). */
    data class Waiting(val view: StatusView, val signature: String, val explorerUrl: String) : PayStage
    data class Failed(val view: StatusView) : PayStage
}

data class PayUiState(
    val stage: PayStage = PayStage.Input,
    val error: String? = null,
    val linkError: PayLink.LinkError? = null,
)

/** The wallet session stayed open past [PayDeps.walletTimeoutMs] without returning a signature. Nothing was signed or sent. */
class WalletTimeoutException : Exception("wallet did not respond")

/** Opens the wallet once and gives the block a signer for the same session. Implemented by the activity-bound wallet layer. */
interface WalletSessions {
    suspend fun <T> withSigner(payer: String, block: suspend (WalletSigner) -> T): T
}

/** Phone RPC used by the pay flow: payment-coordinator RPC plus native balance. */
interface PayRpc : RpcClient {
    suspend fun solBalanceLamports(address: String): Long

    /** `getLatestBlockhash` (confirmed): base58 blockhash + last valid block height. */
    suspend fun latestBlockhash(): Pair<String, Long>
}

/** Side effects of the pay flow. [production] is the only app wiring; tests inject offline fakes. */
class PayDeps(
    val post: suspend (String, JSONObject) -> JSONObject,
    val rpc: (Network) -> PayRpc,
    val chain: (Network) -> ChainLookup,
    val clock: Clock,
    /** Production always passes [SwapReviewPolicy.LIVE_SWAP_ENABLED]. */
    val liveSwapEnabled: Boolean,
    val log: (String) -> Unit,
    /** Max time one wallet session (authorize + sign) may stay open before the app gives up; below the MWA client's own 90 s. */
    val walletTimeoutMs: Long = WALLET_TIMEOUT_MS,
    /** Feature 002 (FR-016): `GET /v1/fiat/rate` for a currency code; tests leave it failing (no fiat). */
    val fiatRate: suspend (String) -> JSONObject = { throw IllegalStateException("no fiat rate") },
) {
    companion object {
        const val WALLET_TIMEOUT_MS = 60_000L

        private fun rpcUrl(network: Network) = if (network == Network.MAINNET) PocHttp.MAINNET_RPC else PocHttp.DEVNET_RPC

        fun production() = PayDeps(
            post = { url, body -> PocHttp.post(url, body) },
            fiatRate = { code -> PocHttp.get("${PocHttp.WORKER}/v1/fiat/rate?currency=$code") },
            rpc = { PocRpcClient(rpcUrl(it)) },
            chain = { network ->
                object : ChainLookup {
                    override suspend fun status(signature: String): SigStatus? {
                        val v = (PocHttp.rpc("getSignatureStatuses", JSONArray().put(JSONArray().put(signature)).put(JSONObject().put("searchTransactionHistory", true)), rpcUrl(network)) as JSONObject).getJSONArray("value")
                        if (v.isNull(0)) return null
                        val st = v.getJSONObject(0)
                        return SigStatus(!st.isNull("err"), if (st.isNull("confirmationStatus")) null else st.getString("confirmationStatus"))
                    }

                    override suspend fun blockHeight(): Long = (PocHttp.rpc("getBlockHeight", JSONArray().put(JSONObject().put("commitment", "confirmed")), rpcUrl(network)) as Number).toLong()
                }
            },
            clock = SystemClock,
            liveSwapEnabled = SwapReviewPolicy.LIVE_SWAP_ENABLED,
            log = { Log.i("GeckoTapPay", it) },
        )
    }
}

/** Android holder for [PayFlow]; all payment logic lives there so it can be exercised offline. */
class PayViewModel(application: Application) : AndroidViewModel(application) {
    private val flow = PayFlow(viewModelScope, Journals.get(application), PayDeps.production())
    val state: StateFlow<PayUiState> = flow.state

    fun clearError() = flow.clearError()
    fun reset() = flow.reset()
    fun cancel() = flow.cancel()
    fun backToRequest(network: Network, payer: String?) = flow.backToRequest(network, payer)
    fun submitLink(text: String, network: Network, payer: String?) = flow.submitLink(text, network, payer)
    fun review(payer: String, network: Network, inputMint: String) = flow.review(payer, network, inputMint)
    fun reviewAgain(payer: String, network: Network) = flow.reviewAgain(payer, network)
    fun refreshExpiredSwapReview(payer: String, network: Network, quoteValidUntilMs: Long) = flow.refreshExpiredSwapReview(payer, network, quoteValidUntilMs)
    fun approve(sessions: WalletSessions, payer: String, network: Network) = flow.approve(sessions, payer, network)
    fun cancelApprove(payer: String, network: Network) = flow.cancelApprove(payer, network)
    fun resume(payer: String, network: Network) = flow.resume(payer, network)
    fun checkAgain(payer: String, network: Network) = flow.checkAgain(payer, network)
    fun stop() = flow.stop()

    internal companion object {
        fun parseOptionsResponse(res: JSONObject): PayFlow.ParsedOptions = PayFlow.parseOptionsResponse(res)
    }
}

/** Payer flow for direct USDC and gated ExactOut payments: resolve link, review, sign-only wallet handoff, send, verify. */
internal class PayFlow(private val scope: CoroutineScope, private val journal: PaymentJournal, private val deps: PayDeps) {
    /** State holder that logs every stage change (main-thread writers only; `update` is a plain read-modify-write). */
    private inner class LoggedState(initial: PayUiState) {
        val flow = MutableStateFlow(initial)
        var value: PayUiState
            get() = flow.value
            set(v) {
                val changed = flow.value != v
                flow.value = v
                if (changed) runCatching { deps.log("stage -> ${describe(v)}") }
            }
        fun update(f: (PayUiState) -> PayUiState) { value = f(value) }
        fun asStateFlow(): StateFlow<PayUiState> = flow.asStateFlow()
    }
    private val _state = LoggedState(PayUiState())
    val state: StateFlow<PayUiState> = _state.asStateFlow()

    private class Resolved(val request: SolanaPay.TransferRequest, val invoiceId: String, val external: Boolean, val expiresAtMs: Long, val network: Network, val fiat: JournalFiat? = null)
    private class Built(val verified: VerifiedPayment, val review: ReviewData, val raw: JSONObject, val requestedAt: Long)

    /** Raised inside the wallet session when the fresh build differs from what was approved. */
    private class ReReview(val fresh: Built, val reason: String) : Exception(reason)
    private class NewReview(val kind: FailureKind, message: String) : Exception(message)

    private var resolved: Resolved? = null
    private var approved: ReviewData? = null

    /** Swap only: the exact Worker build behind [approved]. Signed as reviewed while its quote window is open (FR-012 as amended). */
    private var reviewedBuild: Built? = null
    private var chosenOption: PayOption? = null

    /** Stage summary for logcat: amounts, fees, kinds only (no addresses, references or signatures). */
    private fun describe(s: PayUiState): String {
        val st = s.stage
        val body = when (st) {
            is PayStage.Review -> "Review in=${st.data.inputSymbol} amount=${st.data.terms.amountAtomic} maxIn=${st.data.terms.maxInAtomic} est=${st.data.estimatedInputAtomic} " +
                "fee=${st.data.terms.feeLamports} prio=${st.data.approvedPriorityFeeLamports} rent=${st.data.terms.rentLamports} tempRent=${st.data.temporaryRentLamports} " +
                "walletFee=${st.data.walletFeeNotice} validFor=${st.data.quoteValidUntilMs - now()}ms notice=${st.notice}"
            is PayStage.Working -> "Working '${st.message}' phase=${st.chainPhase}"
            is PayStage.Failed -> "Failed ${st.view.kind} '${st.view.message.take(160)}'"
            is PayStage.Waiting -> "Waiting ${st.view.kind}"
            is PayStage.Done -> "Done status=${st.status}"
            is PayStage.Request -> "Request amount=${st.request.amountAtomic} options=${st.options?.size} note=${st.optionsNote}"
            else -> st::class.simpleName ?: "?"
        }
        return body + (s.error?.let { " error='${it.take(160)}'" } ?: "")
    }

    /** Priority fee the payer accepted after a wallet changed it; applies to the next review only. */
    private var walletFee: Long? = null
    private var job: Job? = null

    /** Read-only lookup of an already signed payment (foreground recovery). Cancelled when the app is hidden; never signs or sends. */
    private var watchJob: Job? = null

    private fun coordinator(network: Network, rpc: PayRpc = deps.rpc(network)) =
        PaymentCoordinator(rpc, deps.clock, PaymentCoordinator.DEFAULT_PRIORITY_CAP_LAMPORTS, deps.log)
    private fun now() = deps.clock.nowMs()

    /** Test hook: waits for the running flow and lookup jobs. */
    internal suspend fun idle() { while (true) { val j = listOfNotNull(job, watchJob, declineJob).filter { it.isActive }; if (j.isEmpty()) return; j.forEach { it.join() } } }
    private fun netName(network: Network) = if (network == Network.MAINNET) "mainnet" else "devnet"
    private fun payNet(network: Network) = if (network == Network.MAINNET) SolanaPay.Network.MAINNET else SolanaPay.Network.DEVNET

    fun clearError() = _state.update { it.copy(error = null, linkError = null) }

    /** Hint to the merchant that the payer gave up; never awaited, never retried. */
    private var declineJob: Job? = null

    /**
     * Payer pressed Cancel. When nothing can be in flight (request, review, or a pre-send failure), tells the Worker the payer
     * cancelled so the merchant screen can leave "waiting". Hint only: the invoice stays OPEN and a payment that still lands counts.
     */
    fun cancel() {
        val r = resolved
        val st = _state.value.stage
        val safe = when (st) {
            is PayStage.Request, is PayStage.Review -> true
            is PayStage.Failed -> !st.view.doNotPayAgain
            else -> false
        }
        if (r != null && safe && now() < r.expiresAtMs) {
            deps.log("payer cancel: sending decline hint from ${describe(_state.value).substringBefore(' ')}")
            sendDecline(r.invoiceId)
        } else {
            deps.log("payer cancel: no decline hint (stage=${describe(_state.value).substringBefore(' ')} resolved=${r != null})")
        }
        reset()
    }

    /** Fire-and-forget decline hint (idempotent on the Worker; a later build for the same request clears it). */
    private fun sendDecline(id: String) {
        declineJob = scope.launch {
            try {
                val res = deps.post("${PocHttp.WORKER}/v1/payments/decline", JSONObject().put("invoiceId", id))
                deps.log("payer cancel: decline recorded=${res.optBoolean("recorded")}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                deps.log("payer cancel: decline hint failed: ${e::class.simpleName}")
            }
        }
    }

    /** Back to the link entry. Local only: nothing was signed or sent. */
    fun reset() {
        job?.cancel(); job = null
        watchJob?.cancel(); watchJob = null
        resolved = null; approved = null; walletFee = null; chosenOption = null; reviewedBuild = null
        _state.value = PayUiState()
    }

    /** Back from review to the request. Nothing was signed. */
    fun backToRequest(network: Network, payer: String?) {
        val r = resolved ?: return reset()
        approved = null; walletFee = null; chosenOption = null; reviewedBuild = null
        loadRequest(r, payer)
    }

    // --- 1. link -> request ---------------------------------------------------------------------------------------

    fun submitLink(text: String, network: Network, payer: String?) {
        if (_state.value.stage == PayStage.Resolving) return
        val req = when (val p = PayLink.parse(text, network)) {
            is PayLink.Result.Valid -> p.request
            is PayLink.Result.Invalid -> return _state.update {
                it.copy(error = p.message, linkError = PayLink.classifyError(p.code, p.message, text.trim()))
            }
        }
        val cleanText = text.trim()
        job?.cancel()
        resolved = null; approved = null; chosenOption = null; walletFee = null; reviewedBuild = null
        _state.value = PayUiState(PayStage.Resolving)
        job = scope.launch {
            try {
                val view = deps.post("${PocHttp.WORKER}/v1/invoices/resolve", JSONObject().put("network", netName(network)).put("uri", cleanText))
                // The server may normalize nothing: the terms it stores must equal what the link said.
                check(
                    view.getString("recipient") == req.recipient && view.getString("mint") == req.mint &&
                        view.getString("amountAtomic").toLong() == req.amountAtomic && view.getString("reference") == req.reference &&
                        view.getString("network") == netName(network),
                ) { "Worker returned different terms" }
                PaymentStatus.requestClosedMessage(view.getString("status"))?.let { msg ->
                    val statusCode = if (view.getString("status") == "EXPIRED") "INVOICE_EXPIRED" else "INVOICE_NOT_OPEN"
                    return@launch failToInput(msg, statusCode, cleanText)
                }
                val expiresAt = java.time.Instant.parse(view.getString("expiresAt")).toEpochMilli()
                val r = Resolved(req, view.getString("id"), view.optString("origin", "native") == "external", expiresAt, network, FiatPricing.fromInvoiceView(view))
                if (now() >= expiresAt) {
                    return@launch failToInput(PaymentStatus.requestClosedMessage("EXPIRED")!!, "INVOICE_EXPIRED", cleanText)
                }
                resolved = r
                loadRequest(r, payer)
            } catch (e: CancellationException) {
                throw e
            } catch (e: PocHttp.HttpException) {
                val (code, msg) = httpError(e)
                failToInput(msg, code, cleanText)
            } catch (e: Exception) {
                deps.log("resolve failed: ${e::class.simpleName}: ${e.message}")
                failToInput("GeckoTap could not check this request. Nothing was sent. Check your connection and try again.", "OFFLINE", cleanText)
            }
        }
    }

    private fun httpError(e: PocHttp.HttpException): Pair<String, String> = when {
        e.status == 409 && e.body.contains("TERMS_MISMATCH") ->
            "TERMS_MISMATCH" to "This reference was already used with different terms. Do not pay. Ask the merchant for a new request."
        e.status == 409 && e.body.contains("INVOICE_EXPIRED") ->
            "INVOICE_EXPIRED" to PaymentStatus.requestClosedMessage("EXPIRED")!!
        e.status == 409 && e.body.contains("INVOICE_NOT_OPEN") ->
            "INVOICE_NOT_OPEN" to PaymentStatus.requestClosedMessage("PAID")!!
        e.status == 403 -> "UNSUPPORTED_QR" to "This network is not enabled."
        e.status == 400 -> "UNSUPPORTED_QR" to "This is not a Solana Pay USDC request."
        else -> "OFFLINE" to "Server unavailable (HTTP ${e.status}). Nothing was sent. Try again."
    }

    private fun failToInput(message: String, code: String = "UNSUPPORTED_QR", rawInput: String? = null) {
        resolved = null
        _state.value = PayUiState(PayStage.Input, message, PayLink.classifyError(code, message, rawInput))
    }

    /** Shows the request and, best effort, the options list (estimates work without a wallet). */
    private fun loadRequest(r: Resolved, payer: String?) {
        val base = PayStage.Request(r.request, r.external, r.expiresAtMs, null, null, null, fiat = r.fiat)
        _state.value = PayUiState(base)
        job = scope.launch {
            val stage = try {
                val body = JSONObject().put("invoiceId", r.invoiceId)
                payer?.let { body.put("payer", it) }
                val res = deps.post("${PocHttp.WORKER}/v1/options", body)
                val parsed = parseOptionsResponse(res)
                base.copy(
                    options = parsed.options,
                    attribution = parsed.attribution,
                    marketAgeSec = parsed.ageSec,
                    marketStale = parsed.stale,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                deps.log("options unavailable: ${e::class.simpleName}")
                base.copy(optionsNote = "Market estimates are unavailable. You can still pay in USDC.")
            }
            _state.update { if (it.stage is PayStage.Request) it.copy(stage = stage) else it }
        }
    }

    // --- 2. request -> review -------------------------------------------------------------------------------------

    fun review(payer: String, network: Network, inputMint: String) {
        val stage = _state.value.stage as? PayStage.Request ?: return
        val r = resolved ?: return
        if (r.network != network) return
        val option = SwapReviewPolicy.select(network, r.request.mint, inputMint, stage.options,
            deps.liveSwapEnabled && r.request.memo == null, now(), r.expiresAtMs) ?: return
        chosenOption = option
        walletFee = null
        startReview(payer, network, option)
    }

    fun reviewAgain(payer: String, network: Network) {
        val option = chosenOption ?: return backToRequest(network, payer)
        if (resolved?.network != network) return reset()
        if (option.direct && walletFee == null) return backToRequest(network, payer)
        startReview(payer, network, option)
    }

    fun refreshExpiredSwapReview(payer: String, network: Network, quoteValidUntilMs: Long) {
        val data = (_state.value.stage as? PayStage.Review)?.data ?: return
        val now = now()
        if (data.terms.maxInAtomic != null && data.quoteValidUntilMs == quoteValidUntilMs &&
            now >= quoteValidUntilMs && now < data.expiresAtMs && resolved?.network == network) {
            reviewAgain(payer, network)
        }
    }

    private fun startReview(payer: String, network: Network, option: PayOption) {
        val r = resolved ?: return
        approved = null
        reviewedBuild = null
        _state.update { it.copy(stage = PayStage.Building, error = null) }
        job = scope.launch {
            try {
                val built = buildVerified(r, payer, network, option)
                approved = built.review
                reviewedBuild = built.takeIf { option.mint != r.request.mint }
                saveInvoice(r, payer)
                val notice = if (built.review.walletFeeNotice) "Your wallet adds its own network fee. It is included below." else null
                _state.value = PayUiState(PayStage.Review(built.review, notice))
            } catch (e: CancellationException) {
                throw e
            } catch (e: NewReview) {
                fail(e.kind, canReview = now() < r.expiresAtMs, network = network)
            } catch (e: Exception) {
                deps.log("review failed: ${e::class.simpleName}: ${e.message}")
                fail(PaymentStatus.classify(e), canReview = true, network = network)
            }
        }
    }

    private fun fail(kind: FailureKind, canReview: Boolean, network: Network, detail: String? = null) {
        _state.value = PayUiState(PayStage.Failed(PaymentStatus.view(kind, canReview, network, detail)))
    }

    private fun saveInvoice(r: Resolved, payer: String) {
        val now = now()
        journal.upsertInvoice(
            JournalInvoice(
                id = r.invoiceId, wallet = payer, network = r.network, direction = Direction.PAID, recipient = r.request.recipient, mint = r.request.mint,
                amountAtomic = r.request.amountAtomic, reference = r.request.reference, label = r.request.label, memo = r.request.memo,
                createdAtMs = now, expiresAtMs = r.expiresAtMs, status = InvoiceStatus.OPEN, external = r.external, fiat = r.fiat,
            ),
        )
    }

    /** Worker build + local verification + independent phone-RPC simulation. Throws when anything is off. */
    private suspend fun buildVerified(r: Resolved, payer: String, network: Network, option: PayOption, pinRoute: List<String>? = null): Built {
        val requestedAt = now()
        check(network == r.network) { "Payment network changed" }
        if (requestedAt >= r.expiresAtMs) throw NewReview(FailureKind.QUOTE_EXPIRED, "Request expired.")
        val isSwap = option.mint != r.request.mint
        check(!isSwap || (network == Network.MAINNET && deps.liveSwapEnabled && r.request.memo == null)) { "Swap unavailable" }
        val buildBody = JSONObject().put("invoiceId", r.invoiceId).put("payer", payer).put("inputMint", option.mint)
        // Fresh build before signing: ask for the DEXes just reviewed so the route does not flip. Narrowing only; every check still runs.
        if (isSwap && !pinRoute.isNullOrEmpty()) buildBody.put("routeDexes", org.json.JSONArray(pinRoute.distinct().take(5)))
        val built = deps.post("${PocHttp.WORKER}/v1/payments/build", buildBody)
        return verifyBuilt(r, payer, network, option, built, requestedAt)
    }

    /**
     * Verifies a Worker build on the phone (policy + phone-RPC ALTs + independent simulation + balances). Used for new builds and to
     * re-check the reviewed swap build right before signing. [requestedAt] fixes the quote window of that build.
     */
    private suspend fun verifyBuilt(r: Resolved, payer: String, network: Network, option: PayOption, built: JSONObject, requestedAt: Long): Built {
        check(network == r.network) { "Payment network changed" }
        val isSwap = option.mint != r.request.mint
        val summary = built.getJSONObject("reviewSummary")
        check(summary.getString("invoiceId") == r.invoiceId && summary.getString("network") == netName(network)) { "Worker built a different invoice" }
        val input = if (isSwap) summary.getJSONObject("input") else null
        check((summary.optString("path") == "swap") == isSwap) { "Worker changed the selected payment path" }
        val swap = input?.let {
            check(it.getString("mint") == option.mint)
            SwapVerifier.SwapExpected(option.mint, it.getString("maxInAtomic").toLong().also { n -> check(n > 0) })
        }
        val wb = WorkerBuild(
            java.util.Base64.getDecoder().decode(built.getString("transactionBase64")),
            built.getString("lastValidBlockHeight").toLong(), summary.getBoolean("merchantAtaExists"), r.invoiceId,
        )
        val rpc = deps.rpc(network)
        val v = coordinator(network, rpc).verify(wb, r.request, payer, swap)
        val merchantRent = ReviewModel.rentFor(v.createsMerchantAta, summary.getLong("ataRentLamports"))
        val swapCosts = if (isSwap) swapAccountCosts(rpc, v, summary) else 0L to 0L
        val rent = Math.addExact(merchantRent, swapCosts.first)
        val priority = walletFee ?: v.priorityFeeLamports
        val terms = ReviewModel.Terms(
            recipient = r.request.recipient, mint = r.request.mint, amountAtomic = r.request.amountAtomic, inputMint = option.mint,
            maxInAtomic = v.maxInAtomic, feeLamports = PaymentVerifier.BASE_FEE_LAMPORTS + priority, rentLamports = rent,
        )
        val estimated = if (isSwap) checkNotNull(v.quotedInAtomic).also { check(it > 0 && it <= checkNotNull(v.maxInAtomic)) } else r.request.amountAtomic
        val native = option.mint == SwapVerifier.NATIVE_MINT
        val balance = if (isSwap && native) rpc.solBalanceLamports(payer) else if (isSwap) {
            rpc.tokenBalance(PaymentVerifier.associatedTokenAddress(payer, option.mint))
        } else option.balanceAtomic
        val feeAndRent = Math.addExact(terms.feeLamports, rent)
        if (isSwap) {
            val sol = if (native) checkNotNull(balance) else rpc.solBalanceLamports(payer)
            val maxInput = checkNotNull(terms.maxInAtomic)
            check(checkNotNull(balance) >= maxInput && sol >= Math.addExact(Math.addExact(feeAndRent, swapCosts.second), if (native) maxInput else 0L)) {
                "INSUFFICIENT_BALANCE"
            }
        }
        val leftover = balance?.let { (it - estimated - (if (native) feeAndRent else 0L)).takeIf { value -> value >= 0 } }
        val route = if (isSwap) summary.getJSONArray("route").let { route ->
            List(route.length()) { route.getString(it) }.also { check(it.isNotEmpty() && it.all(String::isNotBlank)) }
        } else emptyList()
        val expires = if (isSwap) minOf(r.expiresAtMs, requestedAt + SwapReviewPolicy.REVIEW_WINDOW_MS) else r.expiresAtMs
        if (now() >= expires) throw NewReview(FailureKind.QUOTE_EXPIRED, "Quote expired.")
        return Built(v, ReviewData(r.request, r.invoiceId, r.external, r.expiresAtMs, terms, priority, v.createsMerchantAta, walletFee != null,
            option.symbol, option.decimals, estimated, leftover, route, expires, swapCosts.second,
            if (isSwap) checkNotNull(v.routeFingerprint) else null), built, requestedAt)
    }

    /** Derive setup rent from verified instructions and account existence, not only Worker metadata. */
    private suspend fun swapAccountCosts(rpc: PayRpc, v: VerifiedPayment, summary: JSONObject): Pair<Long, Long> {
        val input = checkNotNull(v.swap).inputMint
        val payer = v.expected.payer
        val payerUsdc = PaymentVerifier.associatedTokenAddress(payer, v.request.mint)
        val inputAta = PaymentVerifier.associatedTokenAddress(payer, input)
        val decoded = SwapVerifier.resolve(V0Message.parseTransaction(v.unsignedTx).message, v.lookupTables, PaymentVerifier::base58Encode)
        val setup = decoded.d.instructions.filter { decoded.keys[it.programIdIndex] == PaymentVerifier.ATA_PROGRAM }
            .map { decoded.keys[it.accountIndexes[1]] }.toSet()
        val accounts = rpc.accounts(listOf(payerUsdc, inputAta))
        val payerRent = ReviewModel.rentFor(payerUsdc in setup && accounts[0] == null, summary.getLong("payerUsdcAtaRentLamports"))
        if (input != SwapVerifier.NATIVE_MINT) check(accounts[1] != null) { "Input token account unavailable" }
        // A pre-existing wSOL account must not be closed by a production swap.
        if (input == SwapVerifier.NATIVE_MINT) {
            val closesInputAta = decoded.d.instructions.any {
                decoded.keys[it.programIdIndex] == PaymentVerifier.TOKEN_PROGRAM &&
                    it.data.contentEquals(byteArrayOf(9)) && decoded.keys[it.accountIndexes[0]] == inputAta
            }
            // Snapshot only; the verifier also requires non-idempotent Create, so an account that appears later makes the tx revert.
            check(accounts[1] == null && inputAta in setup && closesInputAta) { "Unsafe native SOL setup" }
        }
        return payerRent to if (input == SwapVerifier.NATIVE_MINT) ReviewModel.ATA_RENT_LAMPORTS else 0L
    }

    // --- 3. approve: sign-only wallet handoff, send, verify -------------------------------------------------------

    fun approve(sessions: WalletSessions, payer: String, network: Network) {
        val r = resolved ?: return
        val data = approved ?: return
        val option = chosenOption ?: return
        if (network != r.network || option.mint != data.terms.inputMint) return
        if (_state.value.stage !is PayStage.Review) return
        approved = null // a second tap cannot start a second signing
        val reviewedSwap = reviewedBuild?.takeIf { it.review === data }
        reviewedBuild = null
        _state.value = PayUiState(PayStage.Working("Checking the payment…"))
        job = scope.launch {
            val coordinator = coordinator(network)
            var attempt: JournalAttempt? = null
            try {
                var extra = 0
                while (true) {
                    if (now() >= data.quoteValidUntilMs) throw NewReview(FailureKind.QUOTE_EXPIRED, "This request expired before it was signed. Nothing was signed.")
                    _state.value = PayUiState(PayStage.Working("Checking the payment…"))
                    // All network work (Worker build, phone-RPC simulation, balances) runs here, in the foreground, BEFORE the wallet opens.
                    // The wallet session below only signs: a backgrounded app on OEM power managers may lose network (bug-connection-not-statble).
                    // Swap inside its quote window: sign exactly the reviewed build (re-verified and re-simulated on the phone just now).
                    // A new Jupiter quote here would almost always differ and loop the payer through review again (2026-12-11 mainnet).
                    // After the window, or after an expired signature, a fresh build is required and any change goes back to review.
                    val fresh = if (reviewedSwap != null && extra == 0) {
                        // Same reviewed transaction with only a new blockhash: the payer gets the full ~60-90 s blockhash life in the
                        // wallet instead of what is left from the review build. Route, amounts and ceiling bytes are unchanged.
                        val (hash, lastValid) = deps.rpc(network).latestBlockhash()
                        val oldTx = java.util.Base64.getDecoder().decode(reviewedSwap.raw.getString("transactionBase64"))
                        val newTx = V0Message.withBlockhash(oldTx, checkNotNull(SolanaPay.base58Decode(hash)))
                        val raw = JSONObject(reviewedSwap.raw.toString())
                            .put("transactionBase64", java.util.Base64.getEncoder().encodeToString(newTx))
                            .put("lastValidBlockHeight", lastValid.toString())
                        deps.log("approve: re-verifying reviewed swap build with fresh blockhash lastValid=$lastValid (quote valid ${data.quoteValidUntilMs - now()}ms)")
                        verifyBuilt(r, payer, network, option, raw, reviewedSwap.requestedAt)
                    } else buildVerified(r, payer, network, option, pinRoute = data.route)
                    // Zero tolerance: anything different from the review (fee, rent, recipient, amount, ceiling) goes back to the payer.
                    if (SwapReviewPolicy.requiresReReview(data.terms, data.routeFingerprint, fresh.review.terms, fresh.review.routeFingerprint) ||
                        data.temporaryRentLamports != fresh.review.temporaryRentLamports) {
                        val why = SwapReviewPolicy.reReviewReasons(data.terms, data.routeFingerprint, fresh.review.terms, fresh.review.routeFingerprint) +
                            if (data.temporaryRentLamports != fresh.review.temporaryRentLamports) " tempRent ${data.temporaryRentLamports}->${fresh.review.temporaryRentLamports}" else ""
                        deps.log("re-review: $why")
                        throw ReReview(fresh, "The payment details changed.")
                    }
                    val now = now()
                    val a = JournalAttempt(
                        id = UUID.randomUUID().toString(), invoiceId = r.invoiceId, wallet = payer, network = network, inputMint = option.mint,
                        inputDecimals = option.decimals, estimatedInAtomic = fresh.review.estimatedInputAtomic, maxInAtomic = fresh.review.terms.maxInAtomic ?: r.request.amountAtomic,
                        feeLamports = fresh.review.terms.feeLamports, rentLamports = fresh.review.terms.rentLamports,
                        blockhash = PaymentVerifier.base58Encode(MessageDecoder.decode(V0Message.parseTransaction(fresh.verified.unsignedTx).message).recentBlockhash),
                        lastValidBlockHeight = fresh.verified.lastValidBlockHeight, signature = null, state = AttemptState.SIGNING, createdAtMs = now, updatedAtMs = now,
                    )
                    journal.upsertAttempt(a)
                    attempt = a
                    val sendBeforeMs = minOf(data.quoteValidUntilMs, fresh.review.quoteValidUntilMs)
                    if (now() >= sendBeforeMs) throw NewReview(FailureKind.QUOTE_EXPIRED, "Quote expired before signing.")
                    _state.value = PayUiState(PayStage.Working("Approve in your wallet…"))
                    // Local checks only inside the session (signed message re-verified against the reviewed one, no I/O).
                    val signedNow = signInWallet(sessions, payer) { signer ->
                        coordinator.sign(fresh.verified, signer, data.terms.maxInAtomic ?: 0L, data.approvedPriorityFeeLamports)
                    }
                    // Signature is durable BEFORE anything is sent, so a crash cannot lose track of a possibly-sent payment.
                    val withSig = a.copy(signature = signedNow.signature, updatedAtMs = now())
                    journal.upsertAttempt(withSig)
                    attempt = withSig
                    val left = coordinator.blocksLeft(fresh.verified.lastValidBlockHeight)
                    // The 20 s quote window gates opening the wallet only. Time spent inside the wallet (auth + review, often >20 s)
                    // does not void the signature: the reviewed ceiling (maxIn) and exact merchant output are enforced on-chain by the
                    // signed transaction itself, so it is sent while its blockhash is valid and the request is still open.
                    val signedSendBeforeMs = r.expiresAtMs
                    deps.log("signed: quote-window-left=${sendBeforeMs - now()}ms request-left=${signedSendBeforeMs - now()}ms blocksLeft=$left")
                    when (ReviewModel.nextAfterDelay(now() >= signedSendBeforeMs, ReviewModel.isStale(left), ReviewModel.SendState.NOT_SENT, extra)) {
                        ReviewModel.Next.PROCEED -> {
                            sendAndVerify(coordinator, fresh.verified, signedNow, withSig, r, payer, network, signedSendBeforeMs)
                            return@launch
                        }
                        ReviewModel.Next.REBUILD -> {
                            journal.upsertAttempt(withSig.copy(state = AttemptState.REJECTED, updatedAtMs = now()))
                            extra++
                            _state.value = PayUiState(PayStage.Working("Signature expired while waiting (not sent). Please approve again."))
                        }
                        else -> {
                            journal.upsertAttempt(withSig.copy(state = AttemptState.REJECTED, updatedAtMs = now()))
                            val kind = if (now() >= signedSendBeforeMs) FailureKind.QUOTE_EXPIRED else FailureKind.SIGNATURE_EXPIRED
                            throw NewReview(kind, "The quote or signature expired before sending. Nothing was sent.")
                        }
                    }
                }
            } catch (e: CancellationException) {
                // Cancelled by the payer (Cancel / back): an attempt that never got a signature was not signed and is closed here.
                if (attempt?.signature == null) markRejected(attempt)
                throw e
            } catch (e: ReReview) {
                markRejected(attempt)
                walletFee = null
                approved = e.fresh.review
                reviewedBuild = e.fresh.takeIf { option.mint != r.request.mint }
                _state.value = PayUiState(PayStage.Review(e.fresh.review, "${e.reason} Review the new details before paying."))
            } catch (e: NewReview) {
                deps.log("approve new review: ${e.kind} ${e.message}")
                markRejected(attempt)
                if (!isActive) return@launch
                fail(e.kind, canReview = now() < r.expiresAtMs, network = network)
            } catch (e: PaymentVerifier.FeeChangedException) {
                deps.log("approve fee changed by wallet: reviewed=${e.reviewedLamports} observed=${e.observedLamports}")
                markRejected(attempt)
                // The wallet set a network fee different from the reviewed one. Signed bytes are dropped; the payer must see the new fee.
                walletFee = e.observedLamports
                val total = PaymentVerifier.BASE_FEE_LAMPORTS + e.observedLamports
                fail(FailureKind.FEE_CHANGED, canReview = true, network = network, detail = "Your wallet set a different network fee (${ReviewModel.lamportsToSol(total)} SOL in total). Nothing was sent. Review again to see and accept it.")
            } catch (e: PaymentVerifier.VerificationException) {
                deps.log("approve verification failed: ${e.message}")
                markRejected(attempt)
                fail(FailureKind.TX_MISMATCH, canReview = true, network = network)
            } catch (e: Exception) {
                deps.log("approve failed: ${e::class.simpleName}: ${e.message}")
                markRejected(attempt)
                // A wallet error surfacing after the payer cancelled must not overwrite the screen they went back to.
                if (!isActive) return@launch
                // An error after the payment was sent or became ambiguous must not claim "nothing was sent".
                val now = attempt?.let { a -> journal.attempts(payer, network).firstOrNull { it.id == a.id } }
                if (now != null && (now.state == AttemptState.SUBMITTED || now.state == AttemptState.UNKNOWN)) waiting(now, network, FailureKind.UNKNOWN_STATUS)
                else fail(PaymentStatus.classify(e), canReview = true, network = network)
            }
        }
    }

    /**
     * One wallet session that only signs, bounded by [PayDeps.walletTimeoutMs]. Logs the session lifecycle (no keys, no bytes)
     * so a stuck handoff can be diagnosed from logcat.
     */
    private suspend fun <T> signInWallet(sessions: WalletSessions, payer: String, block: suspend (WalletSigner) -> T): T {
        val started = System.nanoTime()
        fun ms() = (System.nanoTime() - started) / 1_000_000
        deps.log("wallet session: open")
        try {
            return withTimeout(deps.walletTimeoutMs) {
                try {
                    sessions.withSigner(payer, block)
                } catch (e: CancellationException) {
                    // Separates "timer fired late" from "wallet session cleanup was slow" when the limit is overshot.
                    deps.log("wallet session: cancel requested at ${ms()} ms")
                    throw e
                }
            }.also { deps.log("wallet session: closed ok after ${ms()} ms") }
        } catch (e: TimeoutCancellationException) {
            deps.log("wallet session: no response after ${ms()} ms (limit ${deps.walletTimeoutMs} ms)")
            throw WalletTimeoutException()
        } catch (e: CancellationException) {
            deps.log("wallet session: cancelled after ${ms()} ms")
            throw e
        } catch (e: Exception) {
            val code = (e as? com.solanamobile.seekerconnect.SeekerConnectException)?.code
            deps.log("wallet session: failed after ${ms()} ms: ${e::class.simpleName}${code?.let { " code=$it" } ?: ""}")
            throw e
        }
    }

    /**
     * Payer cancels while GeckoTap waits for the wallet (before anything is sent). Unsigned attempts are closed; an attempt that
     * already has a signature goes to the read-only lookup (never re-signed or re-sent, FR-017).
     */
    fun cancelApprove(payer: String, network: Network) {
        val stage = _state.value.stage as? PayStage.Working ?: return
        if (stage.chainPhase != null) return
        val r = resolved ?: return reset()
        job?.cancel(); job = null
        deps.log("approve cancelled by payer")
        val signed = PaymentRecovery.pending(journal.attempts(payer, network)).firstOrNull { it.invoiceId == r.invoiceId }
        if (signed != null) return watch(signed, payer, network)
        backToRequest(network, payer)
    }

    /** Only an attempt that never reached send may be marked rejected; a sent or unknown one is left for lookup. */
    private fun markRejected(a: JournalAttempt?) {
        if (a == null || a.state != AttemptState.SIGNING) return
        runCatching { journal.upsertAttempt(a.copy(state = AttemptState.REJECTED, updatedAtMs = now())) }
    }

    private suspend fun sendAndVerify(
        coordinator: PaymentCoordinator, v: VerifiedPayment, signed: SignedPayment, attempt: JournalAttempt, r: Resolved, payer: String, network: Network, sendBeforeMs: Long,
    ) {
        _state.value = PayUiState(PayStage.Working("Sending…", ReviewModel.ChainPhase.SENDING))
        var current = attempt
        try {
            coordinator.send(signed, v.lastValidBlockHeight, canBroadcast = { now() < sendBeforeMs })
            current = current.copy(state = AttemptState.SUBMITTED, updatedAtMs = now()).also { journal.upsertAttempt(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: QuoteExpiredBeforeBroadcastException) {
            throw NewReview(FailureKind.QUOTE_EXPIRED, "Quote expired before sending.")
        } catch (e: BlockhashExpiredException) {
            // The blockhash cannot land any more: nothing was accepted by the network.
            journal.upsertAttempt(current.copy(state = AttemptState.FAILED, updatedAtMs = now()))
            return fail(FailureKind.SIGNATURE_EXPIRED, canReview = now() < r.expiresAtMs, network = network)
        } catch (e: Exception) {
            // Outcome unknown: from here only a lookup is allowed. Never re-sign, never rebuild.
            deps.log("send outcome unknown: ${e::class.simpleName}: ${e.message}")
            current = current.copy(state = AttemptState.UNKNOWN, updatedAtMs = now()).also { journal.upsertAttempt(it) }
        }
        track(current, r.invoiceId, payer, network, rebroadcast = signed.signedTx)
    }

    // --- 4. lookup + verification --------------------------------------------------------------------------------

    /**
     * Restore after a restart or a foreground return: every signed attempt that was sent, ambiguous or never recorded a send result
     * continues with a read-only lookup. Nothing is rebuilt, re-signed or re-sent here (FR-017).
     */
    fun resume(payer: String, network: Network) {
        if (job?.isActive == true || watchJob?.isActive == true) return
        val stage = _state.value.stage
        if (stage !is PayStage.Input && stage !is PayStage.Working && stage !is PayStage.Waiting) return
        val a = PaymentRecovery.pending(journal.attempts(payer, network)).firstOrNull() ?: return
        watch(a, payer, network)
    }

    /** "Check again" on the waiting screen: same read-only lookup. */
    fun checkAgain(payer: String, network: Network) {
        if (job?.isActive == true || watchJob?.isActive == true) return
        val a = PaymentRecovery.pending(journal.attempts(payer, network)).firstOrNull() ?: return
        watch(a, payer, network)
    }

    private fun watch(attempt: JournalAttempt, payer: String, network: Network) {
        // A signed attempt without a recorded send result may be on the network: it becomes UNKNOWN, never "not sent".
        val a = PaymentRecovery.toAmbiguous(attempt, now()).also { if (it !== attempt) runCatching { journal.upsertAttempt(it) } }
        _state.value = PayUiState(PayStage.Working("Checking your payment…", ReviewModel.ChainPhase.CONFIRMING))
        watchJob = scope.launch {
            try { track(a, a.invoiceId, payer, network) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                deps.log("resume failed: ${e::class.simpleName}")
                waiting(a, network, FailureKind.UNKNOWN_STATUS)
            }
        }
    }

    /**
     * App hidden: stop the read-only lookup only. The approve job is left alone because opening the wallet hides this app.
     * State stays in the journal; the next foreground resumes the lookup.
     */
    fun stop() { watchJob?.cancel(); watchJob = null }

    private fun explorerUrl(sig: String, network: Network) = "https://solscan.io/tx/$sig${if (network == Network.MAINNET) "" else "?cluster=devnet"}"

    private fun waiting(a: JournalAttempt, network: Network, kind: FailureKind) {
        val sig = a.signature ?: return
        _state.value = PayUiState(PayStage.Waiting(PaymentStatus.view(kind, canReview = false, network = network), sig, explorerUrl(sig, network)))
    }

    private suspend fun track(attempt: JournalAttempt, invoiceId: String, payer: String, network: Network, rebroadcast: ByteArray? = null) {
        val sig = checkNotNull(attempt.signature)
        val explorer = explorerUrl(sig, network)
        _state.value = PayUiState(PayStage.Working("This usually takes a few seconds", ReviewModel.ChainPhase.CONFIRMING))
        var resent = 0
        val again: (suspend () -> Unit)? = rebroadcast?.let { bytes ->
            {
                val got = deps.rpc(network).send(bytes)
                check(got == sig) { "RPC returned different signature" }
                if (++resent % 5 == 1) deps.log("rebroadcast same signed tx (#$resent, not yet seen on chain)")
            }
        }
        val landing = PaymentRecovery.awaitLanding(deps.chain(network), deps.clock, sig, attempt.lastValidBlockHeight, rebroadcast = again)
        if (resent > 0) deps.log("landing=$landing after $resent rebroadcasts")
        val next = PaymentRecovery.journalStateFor(landing, attempt.state)
        if (next != attempt.state) journal.upsertAttempt(attempt.copy(state = next, updatedAtMs = now()))
        when (landing) {
            PaymentRecovery.Landing.FAILED_ONCHAIN -> return fail(FailureKind.FAILED_ONCHAIN, canReview = false, network = network)
            PaymentRecovery.Landing.EXPIRED -> return fail(FailureKind.SIGNATURE_EXPIRED, canReview = false, network = network)
            // Pending or lookup unavailable: stays unresolved and is checked again on the next foreground or "Check again".
            PaymentRecovery.Landing.UNKNOWN -> return waiting(attempt, network, FailureKind.UNKNOWN_STATUS)
            PaymentRecovery.Landing.LANDED -> Unit
        }
        _state.value = PayUiState(PayStage.Working("Confirmed on chain. Checking with the server…", ReviewModel.ChainPhase.VERIFYING))
        verifyLoop(attempt, invoiceId, sig, payer, network, explorer)
    }

    private suspend fun verifyLoop(attempt: JournalAttempt, invoiceId: String, sig: String, payer: String, network: Network, explorer: String) {
        val inv = journal.invoice(payer, network, invoiceId)
        var last: JournalReceipt? = null
        var status: InvoiceStatus? = null
        var serverErrors = 0
        var payerFiatTried = false
        for (i in 0 until VERIFY_TRIES) {
            try {
                val r = deps.post("${PocHttp.WORKER}/v1/payments/verify", JSONObject().put("invoiceId", invoiceId).put("signature", sig))
                serverErrors = 0
                if ((r.optJSONArray("rejected")?.length() ?: 0) > 0) {
                    // On the network but not matched to the request: never offer a new payment.
                    journal.upsertAttempt(attempt.copy(state = AttemptState.FAILED, updatedAtMs = now()))
                    return _state.update { PayUiState(PayStage.Failed(PaymentStatus.view(FailureKind.VERIFY_REJECTED, canReview = false, network = network))) }
                }
                if (inv != null) {
                    val own = ReceiveModel.toJournalReceipts(r, inv).firstOrNull { it.signature == sig }
                    if (own != null) {
                        val receipt = own.copy(
                            payer = own.payer ?: payer,
                            debitAtomic = own.debitAtomic ?: inv.amountAtomic,
                            debitMint = own.debitMint ?: inv.mint,
                        )
                        journal.upsertReceipt(receipt)
                        status = ReceiveModel.statusOf(r)
                        if (status != null) journal.upsertInvoice(inv.copy(status = status))
                        journal.upsertAttempt(attempt.copy(state = AttemptState.VERIFIED, updatedAtMs = now()))
                        last = receipt
                        _state.value = PayUiState(PayStage.Done(sig, status, receipt, doneMessage(receipt), explorer, network, (_state.value.stage as? PayStage.Done)?.fiat ?: inv.fiat))
                        if (inv.fiat == null && !payerFiatTried) { payerFiatTried = true; snapshotPayerFiat(payer, network, inv.id) }
                        if (receipt.commitment == Commitment.FINALIZED) return
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                deps.log("verify retry: ${e::class.simpleName}")
                if (e is PocHttp.HttpException && e.status >= 500) {
                    if (++serverErrors >= SERVER_ERROR_LIMIT) break
                } else {
                    serverErrors = 0
                }
            }
            deps.clock.delay(2_000)
        }
        // Landed on chain, server check pending: still "do not pay again". Attempt stays resolvable.
        if (last == null) waiting(attempt, network, FailureKind.VERIFY_PENDING)
    }

    /**
     * Feature 002 (FR-016): only when the invoice carries no GeckoTap fiat (external request), store the value of the USDC amount in the
     * payer's own fiat at confirmation. Best effort in its own coroutine: never delays or changes the payment result.
     */
    private fun snapshotPayerFiat(payer: String, network: Network, invoiceId: String) {
        scope.launch {
            runCatching {
                val prefs = journal.preferences()
                val c = SettingsModel.pricingCurrency(prefs)
                val q = FiatPricing.parseQuote(deps.fiatRate(c.name), c)
                check(q.usable(now())) { "stale" }
                val cur = journal.invoice(payer, network, invoiceId)?.takeIf { it.direction == Direction.PAID } ?: return@runCatching
                if (cur.fiat != null) return@runCatching
                val f = FiatPricing.referenceOf(cur.amountAtomic, q, JournalFiat.PAYER) ?: return@runCatching
                journal.upsertInvoice(cur.copy(fiat = f))
                (_state.value.stage as? PayStage.Done)?.let { d -> _state.value = PayUiState(d.copy(fiat = f)) }
            }.onFailure { if (it is CancellationException) throw it; deps.log("payer fiat skipped: ${it::class.simpleName}") }
        }
    }

    private fun doneMessage(r: JournalReceipt) =
        if (r.commitment == Commitment.FINALIZED) "Payment finalized. The merchant received exactly ${ReviewModel.display(r.merchantCreditAtomic)} USDC."
        else "Payment confirmed. The merchant received exactly ${ReviewModel.display(r.merchantCreditAtomic)} USDC. Finalizing…"

    internal data class ParsedOptions(
        val options: List<PayOption>,
        val attribution: String?,
        val ageSec: Long?,
        val stale: Boolean,
    )

    internal companion object {
        private const val VERIFY_TRIES = 45
        private const val SERVER_ERROR_LIMIT = 3

        fun parseOptionsResponse(res: JSONObject): ParsedOptions {
            val arr = res.getJSONArray("options")
            val options = (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val effectiveCostUsd = if (o.isNull("effectiveCostUsd")) null else o.optString("effectiveCostUsd", "").ifBlank { null }
                val eligible = o.getBoolean("eligible")
                // Never mark missing-cost or ineligible rows as cheapest.
                val cheapest = o.optBoolean("cheapest", false) && eligible && effectiveCostUsd != null
                PayOption(
                    mint = o.getString("mint"),
                    symbol = o.getString("symbol"),
                    decimals = o.getInt("decimals"),
                    direct = o.getString("path") == "direct",
                    eligible = eligible,
                    reasons = o.getJSONArray("reasons").let { a -> List(a.length()) { a.getString(it) } },
                    estimatedInput = if (o.isNull("estimatedInput")) null else o.getString("estimatedInput"),
                    balanceAtomic = if (o.isNull("payerBalanceAtomic")) null else o.getString("payerBalanceAtomic").toLongOrNull(),
                    flags = o.optJSONArray("flags")?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList(),
                    effectiveCostUsd = effectiveCostUsd,
                    cheapest = cheapest,
                )
            }
            val attribution = res.optJSONObject("attribution")?.let { "${it.getString("text")} (${it.getString("url")})" }
            val market = res.optJSONObject("market")
            val ageSec = if (market != null && !market.isNull("ageSec")) market.optLong("ageSec") else null
            val stale = market?.optBoolean("stale", false) ?: false
            return ParsedOptions(options = options, attribution = attribution, ageSec = ageSec, stale = stale)
        }
    }
}
