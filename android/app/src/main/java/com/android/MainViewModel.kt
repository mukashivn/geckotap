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
import com.solanamobile.seekerconnect.android.MwaSeekerLink
import com.solanamobile.seekerconnect.android.SharedPreferencesAuthorizationCache
import com.solanamobile.seekerconnect.compose.SeekerConnectDialogState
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
    val isLoading: Boolean = false,
    val message: String? = null,
    val pendingReview: String? = null, // non-null = verified unsigned tx waiting for user approval
    val mainnet: Boolean = false,
)

/** Verified, unsigned payment waiting for explicit approval (B4 devnet direct / C5 mainnet swap). */
private class PendingPayment(
    val request: SolanaPay.TransferRequest,
    val expected: PaymentVerifier.Expected,
    val unsignedTx: ByteArray,
    val lastValidBlockHeight: Long,
    val invoiceId: String,
    val mainnet: Boolean = false,
    val swap: SwapVerifier.SwapExpected? = null,
    val lookupTables: Map<String, List<String>> = emptyMap(),
    val swapSymbol: String = "",
    val swapDecimals: Int = 0,
    /** Hard cap on input the owner approved on the review (quoted MAX + price buffer). Every rebuild must stay <= this. */
    val approvedMaxInAtomic: Long = 0,
) {
    val rpcUrl get() = if (mainnet) PocHttp.MAINNET_RPC else PocHttp.DEVNET_RPC
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    val dialogs = SeekerConnectDialogState()

    // Replace with your app's own domain and host a Digital Asset Links file there so
    // wallets can verify your app identity: https://docs.solanamobile.com/android-native/using_mobile_wallet_adapter
    // One Seeker Connect instance per chain (separate auth caches), switched by the POC network toggle.
    private fun makeSeekerConnect(mainnet: Boolean) = SeekerConnect(
        SeekerConnectConfig(
            // Wallets verify this URI against https://geckotap-id.bee-dev.workers.dev/.well-known/assetlinks.json
            // (package fun.geckotap.app + signing cert). Icon is relative to the URI.
            identity = DappIdentity("GeckoTap", "https://geckotap-id.bee-dev.workers.dev", "geckotap-icon-v2.png"),
            chain = if (mainnet) "solana:mainnet" else "solana:devnet",
        ),
        MwaSeekerLink(getApplication<Application>()),
        SharedPreferencesAuthorizationCache(getApplication<Application>(), if (mainnet) "geckotap_auth_mainnet" else "geckotap_auth_devnet"),
        dialogs,
    )

    private val prefs = application.getSharedPreferences("geckotap_poc", android.content.Context.MODE_PRIVATE)
    private val scDevnet = makeSeekerConnect(false)
    private val scMainnet = makeSeekerConnect(true)
    private val seekerConnect get() = if (_uiState.value.mainnet) scMainnet else scDevnet

    private val _uiState = MutableStateFlow(WalletUiState(mainnet = prefs.getBoolean(KEY_MAINNET, false)))
    val uiState: StateFlow<WalletUiState> = _uiState.asStateFlow()

    init {
        scDevnet.authorization
            .onEach { a -> if (!_uiState.value.mainnet) _uiState.update { it.copy(address = a?.accounts?.first()?.address) } }
            .launchIn(viewModelScope)
        scMainnet.authorization
            .onEach { a -> if (_uiState.value.mainnet) _uiState.update { it.copy(address = a?.accounts?.first()?.address) } }
            .launchIn(viewModelScope)
        viewModelScope.launch { scDevnet.restore(); scMainnet.restore() }
    }

    /** POC network toggle. Mainnet = Stage C swap path; every mainnet tx still needs explicit approval. */
    fun toggleNetwork() {
        pending = null
        val mainnet = !_uiState.value.mainnet
        prefs.edit().putBoolean(KEY_MAINNET, mainnet).apply()
        val sc = if (mainnet) scMainnet else scDevnet
        _uiState.update { it.copy(mainnet = mainnet, pendingReview = null, address = sc.authorization.value?.accounts?.firstOrNull()?.address, message = "Network: ${if (mainnet) "MAINNET (real funds)" else "devnet"}") }
    }

    fun connect(host: ComponentActivity) = host.lifecycleScope.launch {
        perform { seekerConnect.connect(host); null }
    }

    fun signMessage(host: ComponentActivity, message: String) = host.lifecycleScope.launch {
        perform {
            val address = checkNotNull(_uiState.value.address)
            val signature = withWalletSession(host, address) { seekerConnect.signMessages(host, listOf(address), listOf(message.encodeToByteArray())) }.single()
            "Signature: ${Base58.encodeToString(signature)}"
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
            buildAndReview(req, payer, JSONObject().put("reference", req.reference), duplicateTest = false)
            null
        }
    }

    /**
     * T19 (devnet POC only): build a SECOND payment for the last invoice (same reference) so the
     * Worker reconciler can be tested with a real duplicate. Needs POC_DEVNET_DUPLICATE_TEST=1 on
     * the Worker; production never re-opens a paid invoice.
     */
    fun prepareDuplicatePayment() = viewModelScope.launch {
        perform {
            pending = null
            _uiState.update { it.copy(pendingReview = null) }
            check(!_uiState.value.mainnet) { "T19 is devnet only" }
            val payer = checkNotNull(_uiState.value.address) { "connect wallet first" }
            val (req, invoiceId) = checkNotNull(lastInvoice) { "pay an invoice first" }
            buildAndReview(req, payer, JSONObject().put("invoiceId", invoiceId).put("duplicateTest", true), duplicateTest = true)
            null
        }
    }

    private var lastInvoice: Pair<SolanaPay.TransferRequest, String>? = null

    private suspend fun buildAndReview(req: SolanaPay.TransferRequest, payer: String, target: JSONObject, duplicateTest: Boolean) {
        val usdc = SolanaPay.USDC.getValue(SolanaPay.Network.DEVNET)
        val built = PocHttp.post(
            "${PocHttp.WORKER}/v1/payments/build",
            target.put("payer", payer).put("inputMint", req.mint),
        )
        val tx = android.util.Base64.decode(built.getString("transactionBase64"), android.util.Base64.NO_WRAP)
        val parsed = V0Message.parseTransaction(tx)
        check(parsed.signatures.size == 1 && parsed.signatures[0].all { it == 0.toByte() }) { "Worker tx must be unsigned" }
        val expected = PaymentVerifier.Expected(payer, req.recipient, req.mint, usdc.decimals, req.amountAtomic, req.reference, req.memo)
        val s = PaymentVerifier.verify(parsed.message, expected, b58)
        val summary = built.getJSONObject("reviewSummary")
        val rent = summary.getLong("ataRentLamports")
        val ataExists = summary.optBoolean("merchantAtaExists", false)
        // Worker claim and local decode must agree; otherwise fail closed.
        check(ataExists != s.createsMerchantAta) { "Worker says ATA exists=$ataExists but tx createsAta=${s.createsMerchantAta}" }
        val invoiceId = summary.getString("invoiceId")
        pending = PendingPayment(req, expected, tx, built.getString("lastValidBlockHeight").toLong(), invoiceId)
        val ataLine = if (s.createsMerchantAta) "merchant USDC account: will be created, rent $rent lamports (paid by you)"
        else "merchant USDC account: exists (no rent)"
        val review = (if (duplicateTest) "!! T19 DUPLICATE TEST: this invoice is already paid !!\n" else "") +
            "REVIEW (devnet, verified locally against QR)\n" +
            "Pay ${SolanaPay.formatAmount(req.amountAtomic, usdc.decimals)} USDC to ${req.recipient.take(4)}…${req.recipient.takeLast(4)}\n" +
            "label=${req.label} memo=${req.memo} ref=${req.reference.take(6)}…\n" +
            "$ataLine\nbase fee 5000 lamports (wallet may add priority fee)\n" +
            "ixs=${s.instructionCount} size=${tx.size} B invoice=${invoiceId.take(8)}…"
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
            val s = b.s
            val cap = s.maxInAtomic + (s.maxInAtomic * PRICE_BUFFER_BPS + 9_999) / 10_000
            pending = b.pending.copyWithCap(cap)
            val summary = b.summary
            val rent = summary.getLong("ataRentLamports") + summary.optLong("payerUsdcAtaRentLamports", 0)
            val review = "!! MAINNET: REAL FUNDS !!\n" +
                "REVIEW (verified locally + simulated on phone RPC: ${PocHttp.rpcLabel(PocHttp.MAINNET_RPC)})\n" +
                "Merchant ${req.recipient.take(4)}…${req.recipient.takeLast(4)} receives EXACTLY ${SolanaPay.formatAmount(req.amountAtomic, usdc.decimals)} USDC\n" +
                "You pay with $symbol: quoted ${SolanaPay.formatAmount(s.quotedInAtomic, decimals)}, MAX now ${SolanaPay.formatAmount(s.maxInAtomic, decimals)} (slippage ${s.slippageBps} bps)\n" +
                "YOU APPROVE AT MOST ${SolanaPay.formatAmount(cap, decimals)} $symbol (MAX + ${PRICE_BUFFER_BPS} bps price buffer for the few seconds until signing)\n" +
                "route=${summary.optJSONArray("route")} swapOut=${s.swapOutAtomic}\n" +
                "fees: base 5000 + priority ${s.priorityFeeLamports} lamports (CU limit ${s.computeUnitLimit}), rent $rent lamports\n" +
                "simulated: ${b.sim.second} CU, merchant delta ${b.sim.first}\n" +
                "memo=${req.memo} ref=${req.reference.take(6)}… ixs=${s.instructionCount} ALTs=${s.lookupTables.size} size=${b.pending.unsignedTx.size} B invoice=${b.pending.invoiceId.take(8)}…\n" +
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

    private class SwapBuild(val pending: PendingPayment, val s: SwapVerifier.Summary, val sim: Pair<Long, Long>, val summary: JSONObject)

    /** Worker build + full local verification + independent phone-RPC simulation. Throws on any mismatch. */
    private suspend fun buildVerifiedSwap(
        req: SolanaPay.TransferRequest, payer: String, target: JSONObject, inputMint: String, symbol: String, decimals: Int,
    ): SwapBuild {
            val usdc = SolanaPay.USDC.getValue(SolanaPay.Network.MAINNET)
            val built = PocHttp.post(
                "${PocHttp.WORKER}/v1/payments/build",
                target.put("payer", payer).put("inputMint", inputMint),
            )
            val tx = android.util.Base64.decode(built.getString("transactionBase64"), android.util.Base64.NO_WRAP)
            val parsed = V0Message.parseTransaction(tx)
            check(parsed.signatures.size == 1 && parsed.signatures[0].all { it == 0.toByte() }) { "Worker tx must be unsigned" }
            val summary = built.getJSONObject("reviewSummary")
            val workerMaxIn = summary.getJSONObject("input").getString("maxInAtomic").toLong()

            // ALT contents from the phone's own RPC (independent of the Worker).
            val tables = MessageDecoder.decode(parsed.message).lookups.map { b58(it.tableKey) }
            val lookupTables = fetchLookupTables(tables)
            val expected = PaymentVerifier.Expected(payer, req.recipient, req.mint, usdc.decimals, req.amountAtomic, req.reference, req.memo)
            val swapExp = SwapVerifier.SwapExpected(inputMint, workerMaxIn)
            val s = SwapVerifier.verify(parsed.message, expected, swapExp, lookupTables, b58)
            val ataExists = summary.optBoolean("merchantAtaExists", false)
            check(ataExists != s.createsMerchantAta) { "Worker says ATA exists=$ataExists but tx createsAta=${s.createsMerchantAta}" }

            // Independent simulation on the phone's RPC: merchant must receive exactly A.
            val merchantAta = PaymentVerifier.associatedTokenAddress(req.recipient, req.mint)
            val sim = independentSimulation(tx, merchantAta, ataExists)
            check(sim.first == req.amountAtomic) { "independent simulation: merchant delta ${sim.first} != ${req.amountAtomic}" }

            check(s.priorityFeeLamports <= OUR_PRIORITY_CAP_LAMPORTS) { "priority fee ${s.priorityFeeLamports} > cap $OUR_PRIORITY_CAP_LAMPORTS" }
            val invoiceId = summary.getString("invoiceId")
            check(!target.has("invoiceId") || target.getString("invoiceId") == invoiceId) { "Worker built a different invoice" }
            val p = PendingPayment(req, expected, tx, built.getString("lastValidBlockHeight").toLong(), invoiceId, true, swapExp, lookupTables, symbol, decimals)
            return SwapBuild(p, s, sim, summary)
    }

    private suspend fun fetchLookupTables(tables: List<String>): Map<String, List<String>> {
        if (tables.isEmpty()) return emptyMap()
        val r = PocHttp.rpc("getMultipleAccounts", JSONArray().put(JSONArray(tables)).put(JSONObject().put("encoding", "base64").put("commitment", "confirmed")), PocHttp.MAINNET_RPC) as JSONObject
        val v = r.getJSONArray("value")
        return tables.mapIndexed { i, t ->
            check(!v.isNull(i)) { "ALT $t not found" }
            val acc = v.getJSONObject(i)
            check(acc.getString("owner") == "AddressLookupTab1e1111111111111111111111111") { "ALT $t wrong owner" }
            val data = android.util.Base64.decode(acc.getJSONArray("data").getString(0), android.util.Base64.DEFAULT)
            check(data.size >= 56 && (data.size - 56) % 32 == 0) { "ALT $t malformed" }
            t to (56 until data.size step 32).map { b58(data.copyOfRange(it, it + 32)) }
        }.toMap()
    }

    /** Returns (merchant USDC delta, units consumed); throws if the simulation fails. */
    private suspend fun independentSimulation(tx: ByteArray, merchantAta: String, ataExists: Boolean): Pair<Long, Long> {
        val pre = if (!ataExists) 0L else ((PocHttp.rpc("getTokenAccountBalance", JSONArray().put(merchantAta).put(JSONObject().put("commitment", "confirmed")), PocHttp.MAINNET_RPC) as JSONObject)
            .getJSONObject("value").getString("amount").toLong())
        val r = PocHttp.rpc(
            "simulateTransaction",
            JSONArray().put(android.util.Base64.encodeToString(tx, android.util.Base64.NO_WRAP)).put(
                JSONObject().put("encoding", "base64").put("sigVerify", false).put("replaceRecentBlockhash", true).put("commitment", "confirmed")
                    .put("accounts", JSONObject().put("encoding", "jsonParsed").put("addresses", JSONArray().put(merchantAta))),
            ),
            PocHttp.MAINNET_RPC,
        ) as JSONObject
        val v = r.getJSONObject("value")
        check(v.isNull("err")) { "independent simulation failed: ${v.get("err")}" }
        val post = v.getJSONArray("accounts").getJSONObject(0).getJSONObject("data").getJSONObject("parsed").getJSONObject("info")
            .getJSONObject("tokenAmount").getString("amount").toLong()
        return (post - pre) to v.optLong("unitsConsumed")
    }

    /**
     * B4 step 2 (explicit user approval): wallet signs only; app re-verifies the SIGNED message
     * (wallet may prepend ComputeBudget) and then broadcasts to devnet itself.
     */
    fun approveAndPay(host: ComponentActivity) = host.lifecycleScope.launch {
        val approved = pending ?: return@launch
        perform {
            pending = null
            _uiState.update { it.copy(pendingReview = null) }
            // Mainnet blockhash lives ~150 blocks (~30 s at current speed). Pattern used by MWA dapps:
            // open the wallet session FIRST (authorize screens are not on the clock), then fetch the
            // blockhash / build INSIDE the session right before the sign request. If the user still
            // takes too long, the expired signature is discarded (never sent; it cannot land) and the
            // wallet is asked once more in the same session. Every rebuild must be no worse than what
            // the owner approved (same invoice/merchant/amount enforced by verify; MAX in <= approved).
            val (p, signedTx) = if (approved.swap != null) withWalletSession(host, approved.expected.payer) {
                seekerConnect.transact(host) { auth ->
                    val acct = auth.accounts.firstOrNull()?.address
                    check(acct == approved.expected.payer) { "Wallet account changed ($acct != ${approved.expected.payer})" }
                    Log.i(TAG, "SESSION open (authorized); building inside session")
                    var round = 1
                    while (true) {
                        val fresh = refreshSwap(approved, round)
                        val signedNow = signTransactions(listOf(fresh.unsignedTx)).single()
                        val left = blocksLeft(fresh.lastValidBlockHeight, fresh.rpcUrl)
                        Log.i(TAG, "SIGN round=$round returned, blocksLeft=$left")
                        if (left > 0 || round >= MAX_SIGN_ROUNDS) return@transact fresh to signedNow
                        Log.i(TAG, "SIGN round=$round EXPIRED in wallet (${-left} blocks late); discarded, NOT sent; asking again")
                        _uiState.update { it.copy(message = "Signature expired while waiting (not sent). Please sign again.") }
                        round++
                    }
                    @Suppress("UNREACHABLE_CODE") error("unreachable")
                }
            } else approved to withWalletSession(host, approved.expected.payer) { seekerConnect.signTransactions(host, listOf(approved.unsignedTx)) }.single()
            val sentMsg = V0Message.parseTransaction(p.unsignedTx).message
            val signed = V0Message.parseTransaction(signedTx)
            check(signed.signatures.size == 1 && signed.signatures[0].any { it != 0.toByte() }) { "wallet returned no signature" }
            val sig = b58(signed.signatures[0])
            Log.i(TAG, "SIGNED_TX_B64=" + android.util.Base64.encodeToString(signedTx, android.util.Base64.NO_WRAP))
            val priorityFee: Long
            if (p.swap != null) {
                val diff = try { SwapVerifier.checkSignedAgainstSent(sentMsg, signed.message, p.lookupTables, b58) } catch (e: PaymentVerifier.VerificationException) {
                    Log.i(TAG, "SIGNED REJECTED (not sent) sig=$sig ${e.message} DIFF=${MessageDecoder.diff(MessageDecoder.decode(sentMsg), MessageDecoder.decode(signed.message), b58).joinToString(" | ")}"); throw e
                }
                val s = try { SwapVerifier.verify(signed.message, p.expected, p.swap, p.lookupTables, b58) } catch (e: PaymentVerifier.VerificationException) {
                    Log.i(TAG, "SIGNED REJECTED (not sent) sig=$sig ${e.message} DIFF=${diff.joinToString(" | ")}"); throw e
                }
                priorityFee = s.priorityFeeLamports
                Log.i(TAG, "SIGNED sig=$sig priorityFee=${s.priorityFeeLamports} cuLimit=${s.computeUnitLimit} cuPrice=${s.computeUnitPriceMicroLamports} DIFF=${diff.joinToString(" | ").ifEmpty { "none" }}")
            } else {
                val diff = PaymentVerifier.checkSignedAgainstSent(sentMsg, signed.message, b58)
                val s = PaymentVerifier.verify(signed.message, p.expected, b58)
                priorityFee = s.priorityFeeLamports
                Log.i(TAG, "SIGNED sig=$sig priorityFee=${s.priorityFeeLamports} cuLimit=${s.computeUnitLimit} cuPrice=${s.computeUnitPriceMicroLamports} DIFF=${diff.joinToString(" | ").ifEmpty { "none" }}")
            }

            // Blockhash comes from the Worker's RPC (Helius); the public node used here can lag
            // a few slots and reject it in preflight with BlockhashNotFound. Resending the SAME signed
            // bytes is safe (same signature, at most one landing), so retry only that error briefly.
            val sendResult = sendWithBlockhashRetry(signedTx, p.rpcUrl, p.lastValidBlockHeight)
            check(sendResult == sig) { "RPC returned different signature $sendResult" }
            Log.i(TAG, "SENT sig=$sig network=${if (p.mainnet) "mainnet" else "devnet"}")
            val status = awaitConfirmation(sig, p.lastValidBlockHeight, p.rpcUrl)
            Log.i(TAG, "STATUS sig=$sig $status")
            if (!p.mainnet) lastInvoice = p.request to p.invoiceId
            val worker = workerVerify(p.invoiceId, sig)
            "$worker\n" +
                "chain status (RPC, informational): $status\n" +
                "sig=$sig\npriorityFee=$priorityFee lamports\nhttps://explorer.solana.com/tx/$sig${if (p.mainnet) "" else "?cluster=devnet"}"
        }
    }

    /**
     * D2 DIAGNOSTIC (temporary): same verified swap tx, but requested via MWA signAndSendTransactions
     * instead of signTransactions, to learn whether Phantom's "request blocked" depends on the sign-only
     * method. Expected test action: owner CANCELS in the wallet. If the owner signs, Phantom itself
     * broadcasts (no app re-verify of the signed bytes before broadcast); app then polls and asks the Worker.
     */
    fun diagnosticSignAndSend(host: ComponentActivity) = host.lifecycleScope.launch {
        val approved = pending ?: return@launch
        if (approved.swap == null || !approved.mainnet) { _uiState.update { it.copy(message = "D2 needs a prepared mainnet swap review") }; return@launch }
        perform {
            pending = null
            _uiState.update { it.copy(pendingReview = null) }
            val (p, sigBytes) = withWalletSession(host, approved.expected.payer) {
                seekerConnect.transact(host) { auth ->
                    val acct = auth.accounts.firstOrNull()?.address
                    check(acct == approved.expected.payer) { "Wallet account changed ($acct != ${approved.expected.payer})" }
                    val fresh = refreshSwap(approved, 1)
                    Log.i(TAG, "D2 request sent to wallet (signAndSendTransactions) invoice=${fresh.invoiceId.take(8)}")
                    val t0 = System.currentTimeMillis()
                    val out = try {
                        signAndSendTransactions(
                            listOf(fresh.unsignedTx),
                            com.solanamobile.seekerconnect.SeekerSignAndSendOptions(null, "confirmed", false, null, null),
                        )
                    } catch (e: SeekerConnectException) {
                        Log.i(TAG, "D2 wallet returned ${e.code} after ${System.currentTimeMillis() - t0} ms: ${e.message}")
                        throw e
                    }
                    Log.i(TAG, "D2 wallet returned ${out.size} signature(s) after ${System.currentTimeMillis() - t0} ms (BROADCAST BY WALLET)")
                    fresh to out.single()
                }
            }
            val sig = b58(sigBytes)
            Log.i(TAG, "D2 SENT_BY_WALLET sig=$sig")
            val status = awaitConfirmation(sig, p.lastValidBlockHeight, p.rpcUrl)
            Log.i(TAG, "D2 STATUS sig=$sig $status")
            val worker = workerVerify(p.invoiceId, sig)
            "D2: wallet signed AND broadcast.\n$worker\nchain status (RPC, informational): $status\nsig=$sig\nhttps://explorer.solana.com/tx/$sig"
        }
    }

    /**
     * D3/D4 DIAGNOSTIC (temporary, cancel-only): asks Phantom to sign a variant of the swap tx to isolate
     * what its scanner blocks. Uses signTransactions (sign-only); the app NEVER broadcasts the result
     * (signed bytes are discarded), so even an accidental confirm cannot move funds.
     * noMemoRef = full payment without memo+reference; noTransfer = swap into payer's own USDC ATA only.
     */
    fun diagnosticVariant(host: ComponentActivity, variant: String) = host.lifecycleScope.launch {
        perform {
            check(_uiState.value.mainnet) { "switch to mainnet first" }
            val payer = checkNotNull(_uiState.value.address) { "connect wallet first" }
            val qr = PocHttp.post(
                "${PocHttp.WORKER}/v1/invoices",
                JSONObject().put("network", "mainnet").put("recipient", TEST_MERCHANT)
                    .put("amountAtomic", "100000").put("label", "Gecko Cafe").put("memo", "geckotap-diag"),
            ).getString("qr")
            val req = SolanaPay.parse(qr, SolanaPay.Network.MAINNET)
            val result = withWalletSession(host, payer) {
                seekerConnect.transact(host) { auth ->
                    val acct = auth.accounts.firstOrNull()?.address
                    check(acct == payer) { "Wallet account changed ($acct != $payer)" }
                    _uiState.update { it.copy(message = "Building diagnostic $variant…") }
                    val built = PocHttp.post(
                        "${PocHttp.WORKER}/v1/payments/build",
                        JSONObject().put("reference", req.reference).put("payer", payer)
                            .put("inputMint", "So11111111111111111111111111111111111111112").put("diag", variant),
                    )
                    check(built.optString("diag") == variant) { "Worker did not return diag $variant" }
                    val tx = android.util.Base64.decode(built.getString("transactionBase64"), android.util.Base64.NO_WRAP)
                    val parsed = V0Message.parseTransaction(tx)
                    val dec = MessageDecoder.decode(parsed.message)
                    check(b58(dec.staticKeys[0]) == payer) { "fee payer is not the connected wallet" }
                    val programs = dec.instructions.map { b58(dec.staticKeys[it.programIdIndex]).take(6) }
                    val maxIn = built.getString("maxInAtomic").toLong()
                    check(maxIn <= 2_000_000L) { "diag maxIn $maxIn too high" }
                    Log.i(TAG, "DIAG $variant request sent to wallet (signTransactions, never broadcast) programs=$programs ixs=${dec.instructions.size} ALTs=${dec.lookups.size} size=${tx.size} maxIn=$maxIn sim=${built.opt("unitsConsumed")}CU")
                    val t0 = System.currentTimeMillis()
                    try {
                        signTransactions(listOf(tx)).single()
                        Log.i(TAG, "DIAG $variant wallet RETURNED A SIGNATURE after ${System.currentTimeMillis() - t0} ms (normal sign screen; signature DISCARDED, NOT sent)")
                        "DIAG $variant: wallet signed (NOT blocked). Signature discarded, nothing sent."
                    } catch (e: SeekerConnectException) {
                        Log.i(TAG, "DIAG $variant wallet returned ${e.code} after ${System.currentTimeMillis() - t0} ms: ${e.message}")
                        "DIAG $variant: wallet returned ${e.code} (nothing sent). Report what Phantom showed."
                    }
                }
            }
            result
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
        if (fresh.s.maxInAtomic > approved.approvedMaxInAtomic) {
            Log.i(TAG, "REFRESH REFUSED round=$round maxIn=${fresh.s.maxInAtomic} > approved cap ${approved.approvedMaxInAtomic}")
            error("REFRESH REFUSED: MAX ${approved.swapSymbol} ${fresh.s.maxInAtomic} > approved cap ${approved.approvedMaxInAtomic} (price moved); nothing signed. Prepare again and re-review")
        }
        val left = blocksLeft(fresh.pending.lastValidBlockHeight, fresh.pending.rpcUrl)
        check(left > 60) { "fresh blockhash already near expiry ($left blocks left); try again" }
        Log.i(TAG, "REFRESHED round=$round maxIn=${fresh.s.maxInAtomic} (approved cap ${approved.approvedMaxInAtomic}) priority=${fresh.s.priorityFeeLamports} sim=${fresh.sim} blocksLeft=$left invoice=${fresh.pending.invoiceId.take(8)}")
        return fresh.pending.copyWithCap(approved.approvedMaxInAtomic)
    }

    private fun PendingPayment.copyWithCap(cap: Long) = PendingPayment(
        request, expected, unsignedTx, lastValidBlockHeight, invoiceId, mainnet, swap, lookupTables, swapSymbol, swapDecimals, cap,
    )

    private suspend fun blocksLeft(lastValidBlockHeight: Long, url: String): Long =
        lastValidBlockHeight - (PocHttp.rpc("getBlockHeight", JSONArray().put(JSONObject().put("commitment", "confirmed")), url) as Number).toLong()

    private suspend fun sendWithBlockhashRetry(signedTx: ByteArray, url: String, lastValidBlockHeight: Long): String {
        val b64 = android.util.Base64.encodeToString(signedTx, android.util.Base64.NO_WRAP)
        val left0 = blocksLeft(lastValidBlockHeight, url)
        Log.i(TAG, "SEND blocksLeft=$left0 rpc=${PocHttp.rpcLabel(url)}")
        check(left0 > 0) { "EXPIRED before send (blockhash too old by ${-left0} blocks): NOT sent, no funds spent. Prepare again." }
        repeat(8) { attempt ->
            try {
                return PocHttp.rpc(
                    "sendTransaction",
                    JSONArray().put(b64).put(JSONObject().put("encoding", "base64").put("preflightCommitment", "confirmed").put("maxRetries", 5)),
                    url,
                ) as String
            } catch (e: IllegalStateException) {
                if (e.message?.contains("BlockhashNotFound") != true || attempt == 7) throw e
                // Retry only while the blockhash can still be valid (RPC lag); past expiry it never lands.
                val left = blocksLeft(lastValidBlockHeight, url)
                check(left > 0) { "EXPIRED during send (blockhash too old): NOT landed, no funds spent. Prepare again." }
                Log.i(TAG, "SEND retry=${attempt + 1} BlockhashNotFound (RPC lag, $left blocks left); resending same signed tx")
                kotlinx.coroutines.delay(1_500)
            }
        }
        error("unreachable")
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
        } catch (e: SeekerConnectException) {
            if (e.code != SeekerConnectException.Code.AUTHORIZATION_DECLINED || prefs.getBoolean(KEY_FRESH_AUTH, false)) throw e
            prefs.edit().putBoolean(KEY_FRESH_AUTH, true).apply()
            Log.i(TAG, "reauthorize declined; switching to fresh-authorize-per-session")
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
        } catch (e: SeekerConnectException) {
            _uiState.update { it.copy(message = "Failed: ${e.code} ${e.message ?: ""}") }
        } catch (e: Exception) {
            _uiState.update { it.copy(message = "Error: ${e::class.simpleName}: ${e.message}") }
        } finally {
            _uiState.update { it.copy(isLoading = false) }
        }
    }

    private companion object {
        const val TAG = "GeckoTapPoc"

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
