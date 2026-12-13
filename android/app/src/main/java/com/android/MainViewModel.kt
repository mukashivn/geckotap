package com.android

import android.app.Application
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import com.funkatronics.encoders.Base58
import com.solanamobile.seekerconnect.DappIdentity
import com.solanamobile.seekerconnect.SeekerConnect
import com.solanamobile.seekerconnect.SeekerConnectConfig
import com.solanamobile.seekerconnect.SeekerConnectException
import com.solanamobile.seekerconnect.SeekerConnectPresenter
import com.solanamobile.seekerconnect.android.MwaSeekerLink
import com.solanamobile.seekerconnect.android.SharedPreferencesAuthorizationCache
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class WalletUiState(
    val address: String? = null,
    val walletName: String = "Solana wallet",
    val isLoading: Boolean = false,
    val isConnecting: Boolean = false,
    val message: String? = null,
    val pendingReview: String? = null, // non-null = verified unsigned tx waiting for user approval
    val mainnet: Boolean = true,
    val defaultExpirySeconds: Int = JournalPreferences.DEFAULT_EXPIRY_SECONDS,
    val pricingCurrency: FiatPricing.Currency = FiatPricing.Currency.USD,
    /** Receive entry mode: true = type the fiat price, false = type USDC (default). */
    val fiatEntry: Boolean = false,
    val walletBalances: WalletBalances? = null,
    /** Raw failure message of the last connect attempt, shown once in a bottom sheet then cleared. */
    val connectError: String? = null,
)

/** Verified, unsigned payment waiting for explicit approval (devnet direct / mainnet swap). Built only from a [VerifiedPayment] (independent simulation passed). */
private class PendingPayment(
    val verified: VerifiedPayment,
    val mainnet: Boolean = false,
    val swapSymbol: String = "",
    val swapDecimals: Int = 0,
    /** Hard cap on input the owner approved on the review (quoted MAX + price buffer). Every rebuild must stay <= this. */
    val approvedMaxInAtomic: Long = 0,
) {
    val request get() = verified.request
    val expected get() = verified.expected
    val unsignedTx get() = verified.unsignedTx
    val lastValidBlockHeight get() = verified.lastValidBlockHeight
    val invoiceId get() = verified.invoiceId
    val swap get() = verified.swap
    val rpcUrl get() = if (mainnet) PocHttp.MAINNET_RPC else PocHttp.DEVNET_RPC
    fun withCap(cap: Long) = PendingPayment(verified, mainnet, swapSymbol, swapDecimals, cap)
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    // Replace with your app's own domain and host a Digital Asset Links file there so
    // wallets can verify your app identity: https://docs.solanamobile.com/android-native/using_mobile_wallet_adapter
    // One Seeker Connect instance per chain (separate auth caches), switched by the POC network toggle.
    // Library modal UI is suppressed via SeekerConnectPresenter.None because the app renders its own sheets (W03–W07, W3B).
    private fun makeSeekerConnect(mainnet: Boolean) = SeekerConnect(
        SeekerConnectConfig(
            // Wallets verify this URI against https://geckotap-id.bee-dev.workers.dev/.well-known/assetlinks.json
            // (package fun.geckotap.app + signing cert). Icon is relative to the URI.
            identity = DappIdentity("GeckoTap", "https://geckotap-id.bee-dev.workers.dev", "geckotap-icon-v2.png"),
            chain = if (mainnet) "solana:mainnet" else "solana:devnet",
        ),
        MwaSeekerLink(getApplication<Application>()),
        SharedPreferencesAuthorizationCache(getApplication<Application>(), if (mainnet) "geckotap_auth_mainnet" else "geckotap_auth_devnet"),
        seekerPresenter(),
    )

    private val journal = Journals.get(application)
    private val prefs = application.getSharedPreferences("geckotap_poc", android.content.Context.MODE_PRIVATE)
    private val scDevnet = makeSeekerConnect(false)
    private val scMainnet = makeSeekerConnect(true)
    private val seekerConnect get() = if (_uiState.value.mainnet) scMainnet else scDevnet

    private val _uiState = MutableStateFlow(
        WalletUiState(
            mainnet = journal.preferences().network == Network.MAINNET,
            defaultExpirySeconds = journal.preferences().defaultExpirySeconds,
            pricingCurrency = SettingsModel.pricingCurrency(journal.preferences()),
            fiatEntry = SettingsModel.fiatEntry(journal.preferences()),
        ),
    )
    val uiState: StateFlow<WalletUiState> = _uiState.asStateFlow()

    private var balanceJob: kotlinx.coroutines.Job? = null

    init {
        scDevnet.authorization
            .onEach { a ->
                if (!_uiState.value.mainnet) {
                    val addr = a?.accounts?.firstOrNull()?.address
                    _uiState.update { it.copy(address = addr, walletName = WalletBalanceReader.walletDisplayName(a?.walletUriBase)) }
                    if (addr != null) refreshBalances() else _uiState.update { it.copy(walletBalances = null) }
                }
            }
            .launchIn(viewModelScope)
        scMainnet.authorization
            .onEach { a ->
                if (_uiState.value.mainnet) {
                    val addr = a?.accounts?.firstOrNull()?.address
                    _uiState.update { it.copy(address = addr, walletName = WalletBalanceReader.walletDisplayName(a?.walletUriBase)) }
                    if (addr != null) refreshBalances() else _uiState.update { it.copy(walletBalances = null) }
                }
            }
            .launchIn(viewModelScope)
        viewModelScope.launch { scDevnet.restore(); scMainnet.restore() }
    }

    /** T042: Reads USDC + SOL balances on the active network from phone's public RPC. Never invents balances. */
    fun refreshBalances() {
        val addr = _uiState.value.address ?: return
        val net = if (_uiState.value.mainnet) Network.MAINNET else Network.DEVNET
        val rpcUrl = if (net == Network.MAINNET) PocHttp.MAINNET_RPC else PocHttp.DEVNET_RPC
        balanceJob?.cancel()
        _uiState.update { it.copy(walletBalances = WalletBalances(net)) }
        balanceJob = viewModelScope.launch {
            val result = WalletBalanceReader.fetch(PocWalletBalanceRpc(PocRpcClient(rpcUrl)), addr, net)
            if (_uiState.value.address == addr && _uiState.value.mainnet == (net == Network.MAINNET)) {
                _uiState.update { it.copy(walletBalances = result) }
            }
        }
    }

    /** Network switch bound to [PaymentJournal] (FR-022a, T030). */
    fun setNetwork(network: Network) {
        pending = null
        val mainnet = network == Network.MAINNET
        SettingsModel.selectNetwork(journal, network)
        val sc = if (mainnet) scMainnet else scDevnet
        val auth = sc.authorization.value
        val addr = auth?.accounts?.firstOrNull()?.address
        _uiState.update {
            it.copy(
                mainnet = mainnet,
                pendingReview = null,
                address = addr,
                walletName = WalletBalanceReader.walletDisplayName(auth?.walletUriBase),
                walletBalances = null,
                message = "Network: ${if (mainnet) "MAINNET (real funds)" else "devnet"}",
            )
        }
        if (addr != null) refreshBalances()
    }

    fun setDefaultExpiry(seconds: Int) {
        val next = SettingsModel.updateDefaultExpiry(journal, seconds)
        _uiState.update { it.copy(defaultExpirySeconds = next.defaultExpirySeconds) }
    }

    fun setPricingCurrency(c: FiatPricing.Currency) {
        val next = SettingsModel.updatePricingCurrency(journal, c)
        _uiState.update { it.copy(pricingCurrency = SettingsModel.pricingCurrency(next)) }
    }

    /** Receive `<fiat> | USDC` switch; remembered across launches (FR-003). */
    fun setFiatEntry(fiat: Boolean) {
        val next = SettingsModel.updateEntryMode(journal, fiat)
        _uiState.update { it.copy(fiatEntry = SettingsModel.fiatEntry(next)) }
    }

    /** POC network toggle (kept for developer harness). */
    fun toggleNetwork() = setNetwork(if (_uiState.value.mainnet) Network.DEVNET else Network.MAINNET)

    private var connectJob: kotlinx.coroutines.Job? = null

    fun connect(host: ComponentActivity) {
        connectJob?.cancel()
        connectJob = host.lifecycleScope.launch {
            _uiState.update { it.copy(connectError = null, isConnecting = true) }
            try {
                perform { seekerConnect.connect(host); null }
            } finally {
                _uiState.update { it.copy(isConnecting = false) }
            }
            val m = _uiState.value.message
            if (ShellModel.connectFailure(m) != null) _uiState.update { it.copy(connectError = m, message = null) }
        }
    }

    fun cancelConnect() {
        connectJob?.cancel()
        connectJob = null
        _uiState.update { it.copy(isConnecting = false, connectError = null, message = null) }
    }

    fun clearConnectError() = _uiState.update { it.copy(connectError = null) }

    fun signMessage(host: ComponentActivity, message: String) = host.lifecycleScope.launch {
        perform {
            val address = checkNotNull(_uiState.value.address)
            val signature = withWalletSession(host, address) { seekerConnect.signMessages(host, listOf(address), listOf(message.encodeToByteArray())) }.single()
            "Signature: ${Base58.encodeToString(signature)}"
        }
    }

    /**
     * T015: one wallet session per approval. The wallet only signs; the app builds, verifies, simulates and sends.
     * Building happens INSIDE the session, right before each sign request, so the blockhash is fresh.
     * Fails closed if the wallet returns another account than the one reviewed.
     */
    fun walletSessions(host: ComponentActivity): WalletSessions = object : WalletSessions {
        override suspend fun <T> withSigner(payer: String, block: suspend (WalletSigner) -> T): T =
            withWalletSession(host, payer) {
                Log.i(PAY_TAG, "wallet session: requesting authorization")
                seekerConnect.transact(host) { auth ->
                    val acct = auth.accounts.firstOrNull()?.address
                    check(acct == payer) { "Wallet account changed ($acct != $payer)" }
                    Log.i(PAY_TAG, "wallet session: authorized, requesting signature")
                    block(WalletSigner { signTransactions(listOf(it)).single().also { Log.i(PAY_TAG, "wallet session: signature returned") } })
                }
            }
    }

    fun capabilities(host: ComponentActivity) = host.lifecycleScope.launch {
        perform {
            val caps = withWalletSession(host, _uiState.value.address) { seekerConnect.transact(host) { _ -> getCapabilities() } }
            "Capabilities: versions=${caps.supportedTransactionVersions} " +
                "maxTx=${caps.maxTransactionsPerRequest} maxMsg=${caps.maxMessagesPerRequest} " +
                "signAndSend=${caps.supportsSignAndSendTransactions} features=${caps.features}"
        }
    }

    private var pending: PendingPayment? = null

    /**
     * B4 step 1 (no wallet): merchant side creates a devnet invoice on the local Worker,
     * payer side parses the QR strictly, asks the Worker to build, and verifies the
     * unsigned tx against the QR before anything is shown to the wallet.
     */
    fun preparePayment(qrOverride: String? = null) = viewModelScope.launch {
        perform {
            pending = null
            _uiState.update { it.copy(pendingReview = null) }
            check(!_uiState.value.mainnet) { "B4 is devnet only" }
            val payer = checkNotNull(_uiState.value.address) { "connect wallet first" }
            val qr = qrOverride ?: PocHttp.post(
                "${PocHttp.WORKER}/v1/invoices",
                JSONObject().put("network", "devnet").put("recipient", TEST_MERCHANT)
                    .put("amountAtomic", "100000").put("label", "Gecko Cafe").put("memo", "geckotap-b4"),
            ).getString("qr")
            Log.i(TAG, "QR=$qr")
            val req = SolanaPay.parse(qr, SolanaPay.Network.DEVNET)
            buildAndReview(req, payer, JSONObject().put("reference", req.reference))
            null
        }
    }

    private fun coordinator(mainnet: Boolean) = PaymentCoordinator(
        PocRpcClient(if (mainnet) PocHttp.MAINNET_RPC else PocHttp.DEVNET_RPC), SystemClock, OUR_PRIORITY_CAP_LAMPORTS,
    ) { Log.i(TAG, it) }

    private fun workerBuild(built: JSONObject, summary: JSONObject) = WorkerBuild(
        android.util.Base64.decode(built.getString("transactionBase64"), android.util.Base64.NO_WRAP),
        built.getString("lastValidBlockHeight").toLong(),
        summary.optBoolean("merchantAtaExists", false),
        summary.getString("invoiceId"),
    )

    private suspend fun buildAndReview(req: SolanaPay.TransferRequest, payer: String, target: JSONObject) {
        val usdc = SolanaPay.USDC.getValue(SolanaPay.Network.DEVNET)
        val built = PocHttp.post(
            "${PocHttp.WORKER}/v1/payments/build",
            target.put("payer", payer).put("inputMint", req.mint),
        )
        val summary = built.getJSONObject("reviewSummary")
        val rent = summary.getLong("ataRentLamports")
        // Local verify + independent phone-RPC simulation; throws (nothing to sign) if either cannot complete.
        val v = coordinator(false).verify(workerBuild(built, summary), req, payer, null)
        pending = PendingPayment(v)
        val ataLine = if (v.createsMerchantAta) "merchant USDC account: will be created, rent $rent lamports (paid by you)"
        else "merchant USDC account: exists (no rent)"
        val review = "REVIEW (devnet, verified locally against QR + simulated on phone RPC)\n" +
            "Pay ${SolanaPay.formatAmount(req.amountAtomic, usdc.decimals)} USDC to ${req.recipient.take(4)}…${req.recipient.takeLast(4)}\n" +
            "label=${req.label} memo=${req.memo} ref=${req.reference.take(6)}…\n" +
            "$ataLine\nbase fee 5000 lamports (wallet may add priority fee)\n" +
            "ixs=${v.instructionCount} size=${v.unsignedTx.size} B invoice=${v.invoiceId.take(8)}…"
        Log.i(TAG, review.replace("\n", " | "))
        _uiState.update { it.copy(pendingReview = review) }
    }

    fun cancelPayment() {
        pending = null
        _uiState.update { it.copy(pendingReview = null, message = "Payment cancelled; nothing signed.") }
    }

    /**
     * C5 step 1 (no wallet): MAINNET invoice paid with another token via Jupiter. The app does not
     * trust the Worker for anything it can check itself: it fetches ALT contents and simulates on
     * its own RPC, and verifies every instruction with SwapVerifier before showing the review.
     */
    fun prepareMainnetSwap(inputMint: String, symbol: String, decimals: Int) = viewModelScope.launch {
        perform {
            pending = null
            _uiState.update { it.copy(pendingReview = null) }
            check(_uiState.value.mainnet) { "switch to mainnet first" }
            val payer = checkNotNull(_uiState.value.address) { "connect wallet first" }
            val usdc = SolanaPay.USDC.getValue(SolanaPay.Network.MAINNET)
            val qr = PocHttp.post(
                "${PocHttp.WORKER}/v1/invoices",
                JSONObject().put("network", "mainnet").put("recipient", TEST_MERCHANT)
                    // No memo: Phantom's tx scanner blocks swap+transfer txs that contain an SPL Memo
                    // instruction (D5 blocked, D6 same tx without memo OK; evidence/mainnet/t06-d5d6-*).
                    // The reference alone identifies the payment (Solana Pay memo is optional).
                    .put("amountAtomic", "100000").put("label", "Gecko Cafe"),
            ).getString("qr")
            Log.i(TAG, "QR=$qr")
            val req = SolanaPay.parse(qr, SolanaPay.Network.MAINNET)
            val b = buildVerifiedSwap(req, payer, JSONObject().put("reference", req.reference), inputMint, symbol, decimals)
            val s = b.v
            val maxIn = checkNotNull(s.maxInAtomic)
            val quoted = checkNotNull(s.quotedInAtomic)
            val cap = maxIn + (maxIn * PRICE_BUFFER_BPS + 9_999) / 10_000
            pending = b.pending.withCap(cap)
            val summary = b.summary
            val rent = summary.getLong("ataRentLamports") + summary.optLong("payerUsdcAtaRentLamports", 0)
            val review = "!! MAINNET: REAL FUNDS !!\n" +
                "REVIEW (verified locally + simulated on phone RPC: ${PocHttp.rpcLabel(PocHttp.MAINNET_RPC)})\n" +
                "Merchant ${req.recipient.take(4)}…${req.recipient.takeLast(4)} receives EXACTLY ${SolanaPay.formatAmount(req.amountAtomic, usdc.decimals)} USDC\n" +
                "You pay with $symbol: quoted ${SolanaPay.formatAmount(quoted, decimals)}, MAX now ${SolanaPay.formatAmount(maxIn, decimals)} (slippage ${s.slippageBps} bps)\n" +
                "YOU APPROVE AT MOST ${SolanaPay.formatAmount(cap, decimals)} $symbol (MAX + ${PRICE_BUFFER_BPS} bps price buffer for the few seconds until signing)\n" +
                "route=${summary.optJSONArray("route")} swapOut=${s.swapOutAtomic}\n" +
                "fees: base 5000 + priority ${s.priorityFeeLamports} lamports (CU limit ${s.computeUnitLimit}), rent $rent lamports\n" +
                "simulated: ${s.simUnitsConsumed} CU, merchant delta ${s.simMerchantDelta}\n" +
                "memo=${req.memo} ref=${req.reference.take(6)}… ixs=${s.instructionCount} ALTs=${s.lookupTableCount} size=${b.pending.unsignedTx.size} B invoice=${b.pending.invoiceId.take(8)}…\n" +
                "On Approve the app rebuilds with a FRESH blockhash (~30 s life on mainnet) and only opens the wallet if " +
                "MAX $symbol <= ${SolanaPay.formatAmount(cap, decimals)} and our priority fee <= $OUR_PRIORITY_CAP_LAMPORTS lamports. Sign within ~20 s."
            Log.i(TAG, review.replace("\n", " | "))
            _uiState.update { it.copy(pendingReview = review) }
            null
        }
    }

    /**
     * Stage D (T22): read-only list of payment options for a 0.1 USDC mainnet invoice. No wallet, no tx.
     * Market data comes from CoinGecko through the Worker (the key never ships in the APK).
     */
    fun paymentOptions() = viewModelScope.launch {
        perform {
            check(_uiState.value.mainnet) { "switch to mainnet first" }
            val inv = PocHttp.post(
                "${PocHttp.WORKER}/v1/invoices",
                JSONObject().put("network", "mainnet").put("recipient", TEST_MERCHANT).put("amountAtomic", "100000").put("label", "Gecko Cafe"),
            )
            val body = JSONObject().put("invoiceId", inv.getString("id"))
            _uiState.value.address?.let { body.put("payer", it) }
            val r = PocHttp.post("${PocHttp.WORKER}/v1/options", body)
            val m = r.getJSONObject("market")
            val sb = StringBuilder("PAYMENT OPTIONS for 0.1 USDC (invoice ${inv.getString("id").take(8)}…)\n")
            sb.append("market observedAt=${m.getString("observedAt")} stale=${m.getBoolean("stale")} age=${m.getInt("ageSec")}s plan=${m.getString("plan")}\n")
            val opts = r.getJSONArray("options")
            for (i in 0 until opts.length()) {
                val o = opts.getJSONObject(i)
                val mk = o.getJSONObject("market")
                fun s(k: String) = if (mk.isNull(k)) "n/a" else mk.getString(k)
                val price = s("priceUsd").let { if (it == "n/a") it else it.toBigDecimal().round(java.math.MathContext(6)).toPlainString() }
                val chg = s("priceChange24hPct").let { if (it == "n/a") it else "%.2f%%".format(it.toDouble()) }
                val res = s("reserveUsd").let { if (it == "n/a") it else "\$%,.0f".format(it.toDouble()) }
                sb.append("${i + 1}. ${o.getString("symbol")} (${o.getString("path")}) ${if (o.getBoolean("eligible")) "OK" else "NOT ELIGIBLE ${o.getJSONArray("reasons")}"}\n")
                sb.append("   ~${if (o.isNull("estimatedInput")) "n/a" else o.getString("estimatedInput")} ${o.getString("symbol")} | price \$$price | 24h $chg | reserve $res\n")
                sb.append("   last trade ${if (mk.isNull("lastTradeAgeSec")) "n/a" else "${mk.getLong("lastTradeAgeSec") / 60} min ago"}" +
                    (if (o.getJSONArray("flags").length() > 0) " | flags ${o.getJSONArray("flags")}" else "") + "\n")
            }
            sb.append("Estimates are informational; the binding MAX input comes from the Jupiter quote at review.\n")
            sb.append(r.getJSONObject("attribution").let { "${it.getString("text")} (${it.getString("url")})" })
            Log.i(TAG, "OPTIONS ${sb.toString().replace("\n", " | ")}")
            sb.toString()
        }
    }

    private class SwapBuild(val pending: PendingPayment, val v: VerifiedPayment, val summary: JSONObject)

    /** Worker build + full local verification + independent phone-RPC simulation (PaymentCoordinator). Throws on any mismatch. */
    private suspend fun buildVerifiedSwap(
        req: SolanaPay.TransferRequest, payer: String, target: JSONObject, inputMint: String, symbol: String, decimals: Int,
    ): SwapBuild {
        val built = PocHttp.post(
            "${PocHttp.WORKER}/v1/payments/build",
            target.put("payer", payer).put("inputMint", inputMint),
        )
        val summary = built.getJSONObject("reviewSummary")
        val workerMaxIn = summary.getJSONObject("input").getString("maxInAtomic").toLong()
        val v = coordinator(true).verify(workerBuild(built, summary), req, payer, SwapVerifier.SwapExpected(inputMint, workerMaxIn))
        check(!target.has("invoiceId") || target.getString("invoiceId") == v.invoiceId) { "Worker built a different invoice" }
        return SwapBuild(PendingPayment(v, true, symbol, decimals), v, summary)
    }

    /**
     * Step 2 (explicit user approval): wallet signs only; PaymentCoordinator re-verifies the SIGNED message
     * (wallet may prepend ComputeBudget) and the app then broadcasts through the phone RPC itself.
     */
    fun approveAndPay(host: ComponentActivity) = host.lifecycleScope.launch {
        val approved = pending ?: return@launch
        perform {
            pending = null
            _uiState.update { it.copy(pendingReview = null) }
            val coordinator = coordinator(approved.mainnet)
            // Mainnet blockhash lives ~150 blocks (~30 s at current speed). Pattern used by MWA dapps:
            // open the wallet session FIRST (authorize screens are not on the clock), then fetch the
            // blockhash / build INSIDE the session right before the sign request. If the user still
            // takes too long, the expired signature is discarded (never sent; it cannot land) and the
            // wallet is asked once more in the same session. Every rebuild must be no worse than what
            // the owner approved (same invoice/merchant/amount enforced by verify; MAX in <= approved).
            val (p, signed) = if (approved.swap != null) withWalletSession(host, approved.expected.payer) {
                seekerConnect.transact(host) { auth ->
                    val acct = auth.accounts.firstOrNull()?.address
                    check(acct == approved.expected.payer) { "Wallet account changed ($acct != ${approved.expected.payer})" }
                    Log.i(TAG, "SESSION open (authorized); building inside session")
                    var round = 1
                    while (true) {
                        val fresh = refreshSwap(approved, round)
                        val signedNow = coordinator.sign(fresh.verified, WalletSigner { signTransactions(listOf(it)).single() }, approved.approvedMaxInAtomic)
                        val left = coordinator.blocksLeft(fresh.lastValidBlockHeight)
                        Log.i(TAG, "SIGN round=$round returned, blocksLeft=$left")
                        if (left > 0 || round >= MAX_SIGN_ROUNDS) return@transact fresh to signedNow
                        Log.i(TAG, "SIGN round=$round EXPIRED in wallet (${-left} blocks late); discarded, NOT sent; asking again")
                        _uiState.update { it.copy(message = "Signature expired while waiting (not sent). Please sign again.") }
                        round++
                    }
                    @Suppress("UNREACHABLE_CODE") error("unreachable")
                }
            } else approved to withWalletSession(host, approved.expected.payer) {
                coordinator.sign(approved.verified, WalletSigner { seekerConnect.signTransactions(host, listOf(it)).single() }, 0L)
            }
            val sig = signed.signature
            val priorityFee = signed.priorityFeeLamports
            Log.i(TAG, "SIGNED sig=$sig priorityFee=$priorityFee DIFF=${signed.diff.joinToString(" | ").ifEmpty { "none" }}")

            // Resending the SAME signed bytes is safe (same signature, at most one landing); the coordinator
            // retries only BlockhashNotFound (RPC lag) and only while the blockhash can still be valid.
            coordinator.send(signed, p.lastValidBlockHeight)
            Log.i(TAG, "SENT sig=$sig network=${if (p.mainnet) "mainnet" else "devnet"}")
            val status = awaitConfirmation(sig, p.lastValidBlockHeight, p.rpcUrl)
            Log.i(TAG, "STATUS sig=$sig $status")
            val worker = workerVerify(p.invoiceId, sig)
            "$worker\n" +
                "chain status (RPC, informational): $status\n" +
                "sig=$sig\npriorityFee=$priorityFee lamports\nhttps://explorer.solana.com/tx/$sig${if (p.mainnet) "" else "?cluster=devnet"}"
        }
    }

    /** Fresh Worker build + full local verify + phone sim; refused if worse than what the owner approved. */
    private suspend fun refreshSwap(approved: PendingPayment, round: Int): PendingPayment {
        val swap = checkNotNull(approved.swap)
        _uiState.update { it.copy(message = "Wallet connected. Fetching fresh blockhash + re-verifying (round $round)…") }
        val fresh = buildVerifiedSwap(
            approved.request, approved.expected.payer, JSONObject().put("invoiceId", approved.invoiceId),
            swap.inputMint, approved.swapSymbol, approved.swapDecimals,
        )
        val freshMaxIn = checkNotNull(fresh.v.maxInAtomic)
        if (freshMaxIn > approved.approvedMaxInAtomic) {
            Log.i(TAG, "REFRESH REFUSED round=$round maxIn=$freshMaxIn > approved cap ${approved.approvedMaxInAtomic}")
            error("REFRESH REFUSED: MAX ${approved.swapSymbol} $freshMaxIn > approved cap ${approved.approvedMaxInAtomic} (price moved); nothing signed. Prepare again and re-review")
        }
        val left = coordinator(true).blocksLeft(fresh.pending.lastValidBlockHeight)
        check(left > 60) { "fresh blockhash already near expiry ($left blocks left); try again" }
        Log.i(TAG, "REFRESHED round=$round maxIn=$freshMaxIn (approved cap ${approved.approvedMaxInAtomic}) priority=${fresh.v.priorityFeeLamports} sim=${fresh.v.simMerchantDelta}/${fresh.v.simUnitsConsumed} blocksLeft=$left invoice=${fresh.pending.invoiceId.take(8)}")
        return fresh.pending.withCap(approved.approvedMaxInAtomic)
    }

    /** Asks the Worker verifier (source of truth). Retries briefly while the tx is still pending there. */
    private suspend fun workerVerify(invoiceId: String, sig: String): String {
        var last = ""
        repeat(10) { attempt ->
            val r = try {
                PocHttp.post("${PocHttp.WORKER}/v1/payments/verify", JSONObject().put("invoiceId", invoiceId).put("signature", sig))
            } catch (e: PocHttp.HttpException) {
                Log.i(TAG, "VERIFY http ${e.status} ${e.body.take(200)}")
                return "WORKER VERIFY ERROR: HTTP ${e.status} ${e.body.take(120)}"
            }
            Log.i(TAG, "VERIFY attempt=$attempt $r")
            val pendingSigs = r.optJSONArray("pending")?.length() ?: 0
            val paid = r.optBoolean("paid")
            last = (if (paid) "WORKER: PAID" else "WORKER: NOT PAID") +
                " status=${r.optString("status")} duplicates=${r.optInt("duplicates")}" +
                " requiresReconciliation=${r.optBoolean("requiresReconciliation")}" +
                " receipts=${r.optJSONArray("receipts")?.length() ?: 0} rejected=${r.optJSONArray("rejected")} pending=$pendingSigs"
            val ownReceipt = (0 until (r.optJSONArray("receipts")?.length() ?: 0))
                .any { r.getJSONArray("receipts").getJSONObject(it).optString("signature") == sig }
            if (ownReceipt || (r.optJSONArray("rejected")?.length() ?: 0) > 0) return last
            kotlinx.coroutines.delay(2_000)
        }
        return "$last (gave up waiting)"
    }

    /** Polls until confirmed/finalized, an on-chain error, or blockhash expiry (unknown != failed). */
    private suspend fun awaitConfirmation(sig: String, lastValidBlockHeight: Long, url: String = PocHttp.DEVNET_RPC): String {
        repeat(60) {
            val v = (PocHttp.rpc("getSignatureStatuses", JSONArray().put(JSONArray().put(sig)), url) as JSONObject).getJSONArray("value")
            if (!v.isNull(0)) {
                val st = v.getJSONObject(0)
                if (!st.isNull("err")) return "FAILED err=${st.get("err")}"
                val c = st.optString("confirmationStatus")
                if (c == "confirmed" || c == "finalized") return c.uppercase()
            } else {
                val height = (PocHttp.rpc("getBlockHeight", JSONArray().put(JSONObject().put("commitment", "confirmed")), url) as Number).toLong()
                if (height > lastValidBlockHeight) return "EXPIRED (blockhash; not landed)"
            }
            kotlinx.coroutines.delay(1_000)
        }
        return "UNKNOWN (still pending; check reference before retrying)"
    }

    private val b58: (ByteArray) -> String = { Base58.encodeToString(it) }

    /** T03: sign-only v0 memo tx on devnet. Never broadcast. */
    fun signV0Test(host: ComponentActivity) = host.lifecycleScope.launch {
        perform {
            val address = checkNotNull(_uiState.value.address)
            val blockhash = Base58.decode(fetchDevnetBlockhash())
            val message = V0Message.memoMessage(
                payer = Base58.decode(address),
                memoProgram = Base58.decode(V0Message.MEMO_PROGRAM_ID),
                recentBlockhash = blockhash,
                memo = "GeckoTap T03 sign-only".encodeToByteArray(),
            )
            val signed = withWalletSession(host, address) {
                seekerConnect.signTransactions(host, listOf(V0Message.unsignedTransaction(message)))
            }.single()
            val parsed = V0Message.parseTransaction(signed)
            val sig = parsed.signatures.firstOrNull()
            val nonZero = sig != null && sig.any { it != 0.toByte() }
            val unchanged = parsed.message.contentEquals(message)
            val b58: (ByteArray) -> String = { Base58.encodeToString(it) }
            val sent = MessageDecoder.decode(message)
            val got = MessageDecoder.decode(parsed.message)
            val diff = MessageDecoder.diff(sent, got, b58)
            val report = "v0 signed (NOT sent): sigs=${parsed.signatures.size} sigNonZero=$nonZero " +
                "messageUnchanged=$unchanged\nSENT: ${MessageDecoder.describe(sent, b58)}\n" +
                "SIGNED: ${MessageDecoder.describe(got, b58)}\nDIFF: ${if (diff.isEmpty()) "none" else diff.joinToString(" | ")}"
            Log.i(TAG, report)
            Log.i(TAG, "SIGNED_MSG_B64=" + android.util.Base64.encodeToString(parsed.message, android.util.Base64.NO_WRAP))
            report
        }
    }

    private suspend fun fetchDevnetBlockhash(): String = withContext(Dispatchers.IO) {
        val conn = URL("https://api.devnet.solana.com").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.setRequestProperty("Content-Type", "application/json")
            val request = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 1)
                .put("method", "getLatestBlockhash")
                .put("params", JSONArray().put(JSONObject().put("commitment", "finalized")))
            conn.outputStream.use { it.write(request.toString().encodeToByteArray()) }
            val body = conn.inputStream.bufferedReader().readText()
            JSONObject(body).getJSONObject("result").getJSONObject("value").getString("blockhash")
        } finally {
            conn.disconnect()
        }
    }

    fun disconnect() = viewModelScope.launch {
        perform { prefs.edit().remove(KEY_FRESH_AUTH).apply(); seekerConnect.disconnect(); null }
    }

    /**
     * Runs one wallet request so that the wallet opens once per user action.
     *
     * Phantom (legacy MWA 1.x session) declines `reauthorize` with a cached auth token.
     * After the first decline we remember that, and before each later request drop the
     * local cache so Seeker Connect does a fresh `authorize` + request in ONE session.
     * Wallets that accept reauthorize (e.g. Fake Wallet) keep the silent path.
     * Fails closed if the wallet returns a different account than the one shown.
     */
    private suspend fun <T> withWalletSession(host: ComponentActivity, expectedAddress: String?, block: suspend () -> T): T {
        if (prefs.getBoolean(KEY_FRESH_AUTH, false)) seekerConnect.disconnect() // local forget only
        val result = try {
            block()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: SeekerConnectException) {
            if (e.code != SeekerConnectException.Code.AUTHORIZATION_DECLINED || prefs.getBoolean(KEY_FRESH_AUTH, false)) throw e
            prefs.edit().putBoolean(KEY_FRESH_AUTH, true).apply()
            Log.i(TAG, "reauthorize declined; switching to fresh-authorize-per-session")
            Log.i(PAY_TAG, "wallet session: reauthorize declined, retrying with fresh authorize")
            block()
        }
        val now = seekerConnect.authorization.value?.accounts?.firstOrNull()?.address
        check(expectedAddress == null || now == expectedAddress) { "Wallet account changed ($now != $expectedAddress); result discarded" }
        return result
    }

    private suspend fun perform(action: suspend () -> String?) {
        _uiState.update { it.copy(isLoading = true, message = null) }
        try {
            val message = action()
            _uiState.update { it.copy(message = message) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: SeekerConnectException) {
            _uiState.update { it.copy(message = "Failed: ${e.code} ${e.message ?: ""}") }
        } catch (e: Exception) {
            _uiState.update { it.copy(message = "Error: ${e::class.simpleName}: ${e.message}") }
        } finally {
            _uiState.update { it.copy(isLoading = false) }
        }
    }

    internal companion object {
        private const val TAG = "GeckoTapPoc"
        private const val PAY_TAG = "GeckoTapPay"

        internal fun seekerPresenter(): SeekerConnectPresenter = SeekerConnectPresenter.None

        /** Owner-provided devnet merchant wallet (public address only). */
        const val TEST_MERCHANT = "7RC8rc3AXNVZ45yyyPkoMTbQetBFfsZwNpoPDz8QUvN2"
        const val KEY_FRESH_AUTH = "fresh_auth_per_session"
        const val KEY_MAINNET = "poc_mainnet"

        /** Max priority fee from OUR ComputeBudget accepted without a new review (wallet-injected CB is capped in SwapVerifier). */
        const val OUR_PRIORITY_CAP_LAMPORTS = 10_000L

        /** Sign requests per Approve when the user is slower than the blockhash life (1 initial + 1 retry). */
        const val MAX_SIGN_ROUNDS = 2

        /** Price buffer on top of the reviewed MAX (Jupiter quotes move every few seconds). 1% = 100 bps. */
        const val PRICE_BUFFER_BPS = 100L
    }
}
