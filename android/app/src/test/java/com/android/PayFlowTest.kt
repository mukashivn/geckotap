package com.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.Base64

/**
 * T054: production pay orchestration (PayFlow, the code behind PayViewModel) driven offline with fake Worker, RPC, clock,
 * wallet and journal. No network, no real wallet; the production live gate stays false (asserted below).
 */
class PayFlowTest {
    private val swapFx = JSONObject(File("../../fixtures/swap/cases.json").readText())
    private val directFx = JSONObject(File("../../fixtures/direct-usdc/cases.json").readText())
    private val b58: (ByteArray) -> String = PaymentVerifier::base58Encode
    private val sol = SwapVerifier.NATIVE_MINT
    private val start = 1_800_000_000_000L

    private class FakeClock(var now: Long) : Clock {
        override fun nowMs() = now
        override suspend fun delay(ms: Long) { now += ms }
    }

    private class MemoryStorage : JournalStorage {
        var text: String? = null
        override fun read() = text
        override fun write(text: String) { this.text = text }
    }

    private inner class FakeRpc(val merchantPre: Long = 5L, val amount: Long) : PayRpc {
        var sendCalls = 0
        override suspend fun accounts(addresses: List<String>): List<RpcAccount?> {
            val alts = swapFx.getJSONObject("lookupTables")
            return addresses.map { a ->
                when {
                    alts.has(a) -> {
                        val keys = alts.getJSONArray(a)
                        val data = ByteArray(56 + 32 * keys.length())
                        for (k in 0 until keys.length()) SolanaPay.base58Decode(keys.getString(k))!!.copyInto(data, 56 + 32 * k)
                        RpcAccount(PaymentCoordinator.ALT_PROGRAM, data)
                    }
                    a == swapFx.getString("payerUsdcAta") -> RpcAccount(PaymentVerifier.TOKEN_PROGRAM, ByteArray(165))
                    else -> null // payer wSOL account does not exist
                }
            }
        }
        override suspend fun tokenBalance(tokenAccount: String) = merchantPre
        override suspend fun simulate(tx: ByteArray, watchTokenAccount: String) = Simulation(null, merchantPre + amount, 100_000)
        override suspend fun blockHeight() = 100L
        override suspend fun send(signedTx: ByteArray): String { sendCalls++; return b58(V0Message.parseTransaction(signedTx).signatures[0]) }
        override suspend fun solBalanceLamports(address: String) = 5_000_000_000L
        var latestCalls = 0
        override suspend fun latestBlockhash(): Pair<String, Long> { latestCalls++; return b58(ByteArray(32) { 9 }) to 250L }
    }

    private class Wallet : WalletSessions {
        var calls = 0
        override suspend fun <T> withSigner(payer: String, block: suspend (WalletSigner) -> T): T =
            block(WalletSigner { tx -> calls++; tx.copyOf().also { for (i in 1..64) it[i] = 7 } })
    }

    /** Fake Worker: records every request; build responses come from [builds] in order (last one repeats). */
    private inner class Worker(
        val network: String, val recipient: String, val mint: String, val amount: Long, val reference: String, val memo: String?,
        val options: JSONArray, val builds: List<JSONObject>, val verifyError: (() -> Throwable)? = null,
    ) {
        val calls = mutableListOf<Pair<String, JSONObject>>()
        var buildCount = 0
        val expiresAt: String = Instant.ofEpochMilli(start + 600_000).toString()

        suspend fun post(url: String, body: JSONObject): JSONObject {
            calls += url.substringAfter("/v1/") to body
            return when (url.substringAfter("/v1/")) {
                "invoices/resolve" -> JSONObject().put("id", "inv-1").put("recipient", recipient).put("mint", mint).put("amountAtomic", amount.toString())
                    .put("reference", reference).put("network", network).put("status", "OPEN").put("expiresAt", expiresAt).put("origin", "native")
                "options" -> JSONObject().put("options", options)
                "payments/build" -> builds[minOf(buildCount++, builds.size - 1)]
                "payments/verify" -> {
                    verifyError?.invoke()?.let { throw it }
                    JSONObject().put("status", "FINALIZED").put("receipts", JSONArray().put(
                        JSONObject().put("signature", b58(ByteArray(64) { 7 })).put("slot", 1).put("amountAtomic", amount.toString()).put("commitment", "finalized")
                            .put("payer", swapFx.getString("payer")).put("debitAtomic", JSONObject.NULL).put("debitMint", JSONObject.NULL)
                            .put("duplicate", false).put("late", false).put("verifiedAt", Instant.ofEpochMilli(start).toString()),
                    ))
                }
                "payments/decline" -> JSONObject().put("invoiceId", body.getString("invoiceId")).put("recorded", true)
                else -> error("unexpected $url")
            }
        }
        fun buildMints() = calls.filter { it.first == "payments/build" }.map { it.second.getString("inputMint") }
        fun verifyCount() = calls.count { it.first == "payments/verify" }
        fun declineCount() = calls.count { it.first == "payments/decline" }
    }

    private fun option(mint: String, symbol: String, decimals: Int, direct: Boolean, eligible: Boolean) = JSONObject()
        .put("mint", mint).put("symbol", symbol).put("decimals", decimals).put("path", if (direct) "direct" else "swap").put("eligible", eligible)
        .put("reasons", JSONArray()).put("estimatedInput", JSONObject.NULL).put("payerBalanceAtomic", "50000000")

    private fun swapBuild(tx: String) = JSONObject().put("transactionBase64", tx).put("lastValidBlockHeight", "150").put("reviewSummary", JSONObject()
        .put("invoiceId", "inv-1").put("network", "mainnet").put("path", "swap").put("merchantAtaExists", true)
        .put("ataRentLamports", 0).put("payerUsdcAtaRentLamports", 0)
        .put("input", JSONObject().put("mint", sol).put("symbol", "SOL").put("decimals", 9).put("quotedInAtomic", swapFx.getString("quotedIn")).put("maxInAtomic", swapFx.getString("maxIn")))
        .put("route", JSONArray().put("PancakeSwap")))

    private val usdc = swapFx.getString("mint")
    private val payer = swapFx.getString("payer")
    private val swapTx = swapFx.getJSONArray("valid").getJSONObject(1).also { check(it.isNull("memo")) }.getString("tx")
    private val mainnetOptions = JSONArray().put(option(usdc, "USDC", 6, true, true)).put(option(sol, "SOL", 9, false, true))
    private val mainnetLink = "solana:${swapFx.getString("recipient")}?amount=0.1&spl-token=$usdc&reference=${swapFx.getString("reference")}"

    private fun mainnetWorker(builds: List<JSONObject>, options: JSONArray = mainnetOptions) =
        Worker("mainnet", swapFx.getString("recipient"), usdc, 100_000, swapFx.getString("reference"), null, options, builds)

    private class Harness(val flow: PayFlow, val journal: PaymentJournal, val clock: FakeClock)

    private fun CoroutineScope.harness(worker: Worker, rpc: FakeRpc, liveSwap: Boolean = true, chainStatus: String = "finalized", walletTimeoutMs: Long = PayDeps.WALLET_TIMEOUT_MS): Harness {
        val clock = FakeClock(start)
        val journal = PaymentJournal(MemoryStorage())
        val deps = PayDeps(
            post = worker::post, rpc = { rpc },
            chain = { object : ChainLookup {
                override suspend fun status(signature: String) = SigStatus(false, chainStatus)
                override suspend fun blockHeight() = 100L
            } },
            clock = clock, liveSwapEnabled = liveSwap, log = {}, walletTimeoutMs = walletTimeoutMs,
        )
        return Harness(PayFlow(this, journal, deps), journal, clock)
    }

    private suspend fun Harness.toRequest(link: String, network: Network) {
        flow.submitLink(link, network, payer); flow.idle()
        val stage = flow.state.value.stage
        assertTrue("request stage, got $stage / ${flow.state.value.error}", stage is PayStage.Request && stage.options != null)
    }

    @Test
    fun cancelBeforeSendingTellsMerchantButNeverAfterSigning() = runBlocking {
        // Pre-send failure (quote expired): Cancel posts the decline hint once.
        val worker = mainnetWorker(listOf(swapBuild(swapTx)))
        val h = harness(worker, FakeRpc(amount = 100_000))
        h.toRequest(mainnetLink, Network.MAINNET)
        h.flow.review(payer, Network.MAINNET, sol); h.flow.idle()
        h.clock.now = (h.flow.state.value.stage as PayStage.Review).data.quoteValidUntilMs
        h.flow.approve(Wallet(), payer, Network.MAINNET); h.flow.idle()
        assertTrue(h.flow.state.value.stage is PayStage.Failed)
        h.flow.cancel(); h.flow.idle()
        assertEquals(1, worker.declineCount())
        assertEquals("inv-1", worker.calls.last { it.first == "payments/decline" }.second.getString("invoiceId"))
        assertTrue(h.flow.state.value.stage is PayStage.Input)

        // Paid: leaving the Done screen never sends a decline.
        val paid = mainnetWorker(listOf(swapBuild(swapTx)))
        val h2 = harness(paid, FakeRpc(amount = 100_000))
        h2.toRequest(mainnetLink, Network.MAINNET)
        h2.flow.review(payer, Network.MAINNET, sol); h2.flow.idle()
        h2.flow.approve(Wallet(), payer, Network.MAINNET); h2.flow.idle()
        assertTrue(h2.flow.state.value.stage is PayStage.Done)
        h2.flow.cancel(); h2.flow.idle()
        assertEquals(0, paid.declineCount())
    }

    @Test
    fun liveSwapGateMatchesBuildConfiguration() {
        val demoRequested = System.getProperty("geckotap.test.demoSwap") == "true"
        // Debug: only with -PgeckotapDemoSwap=true. Release: on (owner decision 2026-12-11; Worker caps mainnet amount).
        val expected = if (BuildConfig.DEBUG) demoRequested else true
        assertEquals(expected, SwapReviewPolicy.LIVE_SWAP_ENABLED)
        assertEquals(expected, PayDeps.production().liveSwapEnabled)
    }

    @Test
    fun eligibleSwapKeepsSelectedMintThroughVerificationSigningAndJournal() = runBlocking {
        val worker = mainnetWorker(listOf(swapBuild(swapTx)))
        val rpc = FakeRpc(amount = 100_000)
        val h = harness(worker, rpc)
        h.toRequest(mainnetLink, Network.MAINNET)

        h.flow.review(payer, Network.MAINNET, sol); h.flow.idle()
        val review = (h.flow.state.value.stage as PayStage.Review).data
        assertEquals(sol, review.terms.inputMint)
        assertEquals(swapFx.getString("maxIn").toLong(), review.terms.maxInAtomic)
        assertEquals(swapFx.getString("quotedIn").toLong(), review.estimatedInputAtomic)
        assertEquals(listOf("PancakeSwap"), review.route)
        assertNotNull(review.routeFingerprint)
        assertEquals(start + SwapReviewPolicy.REVIEW_WINDOW_MS, review.quoteValidUntilMs)
        assertEquals(ReviewModel.ATA_RENT_LAMPORTS, review.temporaryRentLamports)

        val wallet = Wallet()
        h.flow.approve(wallet, payer, Network.MAINNET); h.flow.idle()
        assertTrue("done, got ${h.flow.state.value.stage}", h.flow.state.value.stage is PayStage.Done)
        assertEquals(listOf(sol), worker.buildMints()) // inside the quote window the reviewed build is signed; no second quote
        val builds = worker.calls.filter { it.first == "payments/build" }.map { it.second }
        assertTrue("review build is not pinned", !builds[0].has("routeDexes"))
        assertEquals(1, wallet.calls)
        assertEquals(1, rpc.sendCalls)
        val attempt = h.journal.attempts(payer, Network.MAINNET).single()
        assertEquals(sol, attempt.inputMint)
        assertEquals(9, attempt.inputDecimals)
        assertEquals(review.terms.maxInAtomic, attempt.maxInAtomic)
        assertEquals(AttemptState.VERIFIED, attempt.state)
        assertEquals(1, h.journal.receipts(payer, Network.MAINNET).size)
    }

    @Test
    fun insideQuoteWindowSignsExactlyTheReviewedRoute() = runBlocking {
        // The Worker would now return a different route with the same labels; it must never reach the wallet unreviewed.
        val variant = swapFx.getJSONObject("routeVariant").getString("tx")
        val worker = mainnetWorker(listOf(swapBuild(swapTx), swapBuild(variant)))
        val rpc = FakeRpc(amount = 100_000)
        val h = harness(worker, rpc)
        h.toRequest(mainnetLink, Network.MAINNET)
        h.flow.review(payer, Network.MAINNET, sol); h.flow.idle()

        var signedMessage: ByteArray? = null
        val wallet = object : WalletSessions {
            override suspend fun <T> withSigner(payer: String, block: suspend (WalletSigner) -> T): T =
                block(WalletSigner { tx -> signedMessage = V0Message.parseTransaction(tx).message; tx.copyOf().also { for (i in 1..64) it[i] = 7 } })
        }
        h.flow.approve(wallet, payer, Network.MAINNET); h.flow.idle()
        assertTrue("done, got ${h.flow.state.value.stage}", h.flow.state.value.stage is PayStage.Done)
        assertEquals(1, worker.buildMints().size)
        val reviewed = V0Message.parseTransaction(Base64.getDecoder().decode(swapTx)).message
        val got = MessageDecoder.decode(checkNotNull(signedMessage))
        val want = MessageDecoder.decode(reviewed)
        assertTrue("only the blockhash is refreshed", MessageDecoder.diff(want, got, b58).all { it.startsWith("blockhash") })
        assertTrue("fresh blockhash", got.recentBlockhash.contentEquals(ByteArray(32) { 9 }))
        assertEquals(1, rpc.latestCalls)
        assertEquals(1, rpc.sendCalls)
    }

    /** Same transaction with only the recent blockhash replaced (what a fresh build within the window may legitimately do). */
    private fun withNewBlockhash(txB64: String): String {
        val tx = Base64.getDecoder().decode(txB64)
        val sigs = tx[0].toInt(); check(sigs in 1..127)
        val msg = 1 + 64 * sigs
        check(tx[msg].toInt() and 0xFF == 0x80)
        val keys = tx[msg + 4].toInt(); check(keys in 1..127)
        val bh = msg + 5 + 32 * keys
        for (i in 0 until 32) tx[bh + i] = (tx[bh + i].toInt() xor 0x5A).toByte()
        return Base64.getEncoder().encodeToString(tx)
    }

    @Test
    fun blockhashRefreshAloneIsNotARouteChange() = runBlocking {
        val fresh = withNewBlockhash(swapTx)
        assertTrue(fresh != swapTx)
        val worker = mainnetWorker(listOf(swapBuild(swapTx), swapBuild(fresh)))
        val rpc = FakeRpc(amount = 100_000)
        val h = harness(worker, rpc)
        h.toRequest(mainnetLink, Network.MAINNET)
        h.flow.review(payer, Network.MAINNET, sol); h.flow.idle()

        val wallet = Wallet()
        h.flow.approve(wallet, payer, Network.MAINNET); h.flow.idle()
        assertTrue("done, got ${h.flow.state.value.stage}", h.flow.state.value.stage is PayStage.Done)
        assertEquals(1, wallet.calls)
        assertEquals(1, rpc.sendCalls)
    }

    @Test
    fun slowWalletAfterTimelyApproveStillSendsWhileBlockhashValid() = runBlocking {
        // Approve tapped inside the 20 s window; the payer then takes 30 s in the wallet (2026-12-11 mainnet: 20.6 s).
        // Jupiter's slippage ceiling is enforced on-chain, so the signature is sent while the blockhash is valid.
        val worker = mainnetWorker(listOf(swapBuild(swapTx)))
        val rpc = FakeRpc(amount = 100_000)
        val h = harness(worker, rpc)
        h.toRequest(mainnetLink, Network.MAINNET)
        h.flow.review(payer, Network.MAINNET, sol); h.flow.idle()
        val review = (h.flow.state.value.stage as PayStage.Review).data
        val slow = object : WalletSessions {
            override suspend fun <T> withSigner(payer: String, block: suspend (WalletSigner) -> T): T {
                h.clock.now = review.quoteValidUntilMs + 10_000
                return block(WalletSigner { tx -> tx.copyOf().also { for (i in 1..64) it[i] = 7 } })
            }
        }
        h.flow.approve(slow, payer, Network.MAINNET); h.flow.idle()
        assertTrue("done, got ${h.flow.state.value.stage}", h.flow.state.value.stage is PayStage.Done)
        assertEquals(1, rpc.sendCalls)
    }

    @Test
    fun expiredQuoteNeverOpensWallet() = runBlocking {
        val worker = mainnetWorker(listOf(swapBuild(swapTx)))
        val rpc = FakeRpc(amount = 100_000)
        val h = harness(worker, rpc)
        h.toRequest(mainnetLink, Network.MAINNET)
        h.flow.review(payer, Network.MAINNET, sol); h.flow.idle()
        val review = (h.flow.state.value.stage as PayStage.Review).data
        h.clock.now = review.quoteValidUntilMs

        val wallet = Wallet()
        h.flow.approve(wallet, payer, Network.MAINNET); h.flow.idle()
        assertEquals(FailureKind.QUOTE_EXPIRED, (h.flow.state.value.stage as PayStage.Failed).view.kind)
        assertEquals(0, wallet.calls)
        assertEquals(0, rpc.sendCalls)
        assertEquals(1, worker.buildMints().size)
    }

    @Test
    fun unavailableOrGatedSwapDoesNotBuildOrFallBack() = runBlocking {
        val ineligible = JSONArray().put(option(usdc, "USDC", 6, true, true)).put(option(sol, "SOL", 9, false, false))
        for ((options, live) in listOf(ineligible to true, mainnetOptions to false)) {
            val worker = mainnetWorker(listOf(swapBuild(swapTx)), options)
            val h = harness(worker, FakeRpc(amount = 100_000), liveSwap = live)
            h.toRequest(mainnetLink, Network.MAINNET)
            h.flow.review(payer, Network.MAINNET, sol); h.flow.idle()
            assertTrue(h.flow.state.value.stage is PayStage.Request)
            assertTrue("no build, no silent USDC", worker.buildMints().isEmpty())
        }
    }

    @Test
    fun devnetIsDirectOnly() = runBlocking {
        val c = directFx.getJSONArray("valid").getJSONObject(0)
        val r = c.getJSONObject("request")
        val devUsdc = r.getString("mint")
        val tx = Base64.getDecoder().decode(c.getString("tx"))
        val expected = PaymentVerifier.Expected(directFx.getString("payer"), r.getString("recipient"), devUsdc, 6, r.getString("amountAtomic").toLong(), r.getString("reference"), r.getString("memo"))
        val creates = PaymentVerifier.verify(V0Message.parseTransaction(tx).message, expected, b58).createsMerchantAta
        val build = JSONObject().put("transactionBase64", c.getString("tx")).put("lastValidBlockHeight", "150").put("reviewSummary", JSONObject()
            .put("invoiceId", "inv-1").put("network", "devnet").put("path", "direct").put("merchantAtaExists", !creates).put("ataRentLamports", 2_039_280))
        val options = JSONArray().put(option(devUsdc, "USDC", 6, true, true)).put(option(sol, "SOL", 9, false, true))
        val worker = Worker("devnet", r.getString("recipient"), devUsdc, r.getString("amountAtomic").toLong(), r.getString("reference"), r.getString("memo"), options, listOf(build))
        val h = harness(worker, FakeRpc(merchantPre = 0, amount = r.getString("amountAtomic").toLong()))
        val link = "solana:${r.getString("recipient")}?amount=0.1&spl-token=$devUsdc&reference=${r.getString("reference")}&memo=${r.getString("memo")}"
        h.toRequest(link, Network.DEVNET)

        h.flow.review(payer, Network.DEVNET, sol); h.flow.idle()
        assertTrue(h.flow.state.value.stage is PayStage.Request)
        assertTrue(worker.buildMints().isEmpty())

        h.flow.review(payer, Network.DEVNET, devUsdc); h.flow.idle()
        val review = (h.flow.state.value.stage as PayStage.Review).data
        assertEquals(listOf(devUsdc), worker.buildMints())
        assertEquals(devUsdc, review.terms.inputMint)
        assertEquals(null, review.routeFingerprint)
    }

    @Test
    fun chainStepsMarkConfirmedDoneOnceVerifying() {
        val confirming = ReviewModel.chainSteps(ReviewModel.ChainPhase.CONFIRMING).associateBy { it.label }
        assertTrue(confirming["Approved"]!!.done)
        assertTrue(confirming["Sent"]!!.done)
        assertFalse(confirming["Confirming"]!!.done)
        assertTrue(confirming["Confirming"]!!.active)
        assertFalse(confirming["Complete"]!!.active)

        val verifying = ReviewModel.chainSteps(ReviewModel.ChainPhase.VERIFYING).associateBy { it.label }
        assertTrue(verifying["Confirming"]!!.done)
        assertFalse(verifying["Confirming"]!!.active)
        assertTrue(verifying["Complete"]!!.active)
    }

    @Test
    fun repeatedVerify500AdvancesPastConfirmedAndStopsEarly() = runBlocking {
        val c = directFx.getJSONArray("valid").getJSONObject(0)
        val r = c.getJSONObject("request")
        val devUsdc = r.getString("mint")
        val tx = Base64.getDecoder().decode(c.getString("tx"))
        val expected = PaymentVerifier.Expected(directFx.getString("payer"), r.getString("recipient"), devUsdc, 6, r.getString("amountAtomic").toLong(), r.getString("reference"), r.getString("memo"))
        val creates = PaymentVerifier.verify(V0Message.parseTransaction(tx).message, expected, b58).createsMerchantAta
        val build = JSONObject().put("transactionBase64", c.getString("tx")).put("lastValidBlockHeight", "150").put("reviewSummary", JSONObject()
            .put("invoiceId", "inv-1").put("network", "devnet").put("path", "direct").put("merchantAtaExists", !creates).put("ataRentLamports", 2_039_280))
        val options = JSONArray().put(option(devUsdc, "USDC", 6, true, true))
        val worker = Worker(
            "devnet", r.getString("recipient"), devUsdc, r.getString("amountAtomic").toLong(),
            r.getString("reference"), r.getString("memo"), options, listOf(build),
            verifyError = { PocHttp.HttpException(500, """{"code":"INTERNAL"}""") },
        )
        val rpc = FakeRpc(merchantPre = 0, amount = r.getString("amountAtomic").toLong())
        val h = harness(worker, rpc, chainStatus = "confirmed")
        val seen = mutableListOf<PayStage>()
        val collector = launch(Dispatchers.Unconfined) { h.flow.state.collect { seen += it.stage } }
        try {
            val link = "solana:${r.getString("recipient")}?amount=0.1&spl-token=$devUsdc&reference=${r.getString("reference")}&memo=${r.getString("memo")}"
            h.toRequest(link, Network.DEVNET)
            h.flow.review(payer, Network.DEVNET, devUsdc); h.flow.idle()
            val wallet = Wallet()
            h.flow.approve(wallet, payer, Network.DEVNET); h.flow.idle()

            assertTrue(seen.any { it is PayStage.Working && it.chainPhase == ReviewModel.ChainPhase.VERIFYING && it.message != "This usually takes a few seconds" })
            val waiting = h.flow.state.value.stage as PayStage.Waiting
            assertEquals(FailureKind.VERIFY_PENDING, waiting.view.kind)
            assertTrue(waiting.explorerUrl.contains("cluster=devnet"))
            assertEquals(3, worker.verifyCount())
            assertEquals(1, wallet.calls)
            assertEquals(1, rpc.sendCalls)
            assertEquals(AttemptState.SUBMITTED, h.journal.attempts(payer, Network.DEVNET).single().state)
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun finalizedChainAndOkVerifyCompletesWithReceipt() = runBlocking {
        val c = directFx.getJSONArray("valid").getJSONObject(0)
        val r = c.getJSONObject("request")
        val devUsdc = r.getString("mint")
        val tx = Base64.getDecoder().decode(c.getString("tx"))
        val expected = PaymentVerifier.Expected(directFx.getString("payer"), r.getString("recipient"), devUsdc, 6, r.getString("amountAtomic").toLong(), r.getString("reference"), r.getString("memo"))
        val creates = PaymentVerifier.verify(V0Message.parseTransaction(tx).message, expected, b58).createsMerchantAta
        val build = JSONObject().put("transactionBase64", c.getString("tx")).put("lastValidBlockHeight", "150").put("reviewSummary", JSONObject()
            .put("invoiceId", "inv-1").put("network", "devnet").put("path", "direct").put("merchantAtaExists", !creates).put("ataRentLamports", 2_039_280))
        val options = JSONArray().put(option(devUsdc, "USDC", 6, true, true))
        val worker = Worker("devnet", r.getString("recipient"), devUsdc, r.getString("amountAtomic").toLong(), r.getString("reference"), r.getString("memo"), options, listOf(build))
        val rpc = FakeRpc(merchantPre = 0, amount = r.getString("amountAtomic").toLong())
        val h = harness(worker, rpc, chainStatus = "finalized")
        val link = "solana:${r.getString("recipient")}?amount=0.1&spl-token=$devUsdc&reference=${r.getString("reference")}&memo=${r.getString("memo")}"
        h.toRequest(link, Network.DEVNET)
        h.flow.review(payer, Network.DEVNET, devUsdc); h.flow.idle()
        val wallet = Wallet()
        h.flow.approve(wallet, payer, Network.DEVNET); h.flow.idle()

        assertTrue(h.flow.state.value.stage is PayStage.Done)
        assertEquals(AttemptState.VERIFIED, h.journal.attempts(payer, Network.DEVNET).single().state)
        assertEquals(1, h.journal.receipts(payer, Network.DEVNET).size)
    }

    // --- bug-connection-not-statble: the wallet session only signs, is bounded, and can be stopped -----------------

    private class Devnet(val worker: Worker, val rpc: FakeRpc, val link: String, val usdc: String)

    private fun devnet(): Devnet {
        val c = directFx.getJSONArray("valid").getJSONObject(0)
        val r = c.getJSONObject("request")
        val devUsdc = r.getString("mint")
        val tx = Base64.getDecoder().decode(c.getString("tx"))
        val expected = PaymentVerifier.Expected(directFx.getString("payer"), r.getString("recipient"), devUsdc, 6, r.getString("amountAtomic").toLong(), r.getString("reference"), r.getString("memo"))
        val creates = PaymentVerifier.verify(V0Message.parseTransaction(tx).message, expected, b58).createsMerchantAta
        val build = JSONObject().put("transactionBase64", c.getString("tx")).put("lastValidBlockHeight", "150").put("reviewSummary", JSONObject()
            .put("invoiceId", "inv-1").put("network", "devnet").put("path", "direct").put("merchantAtaExists", !creates).put("ataRentLamports", 2_039_280))
        val options = JSONArray().put(option(devUsdc, "USDC", 6, true, true))
        val worker = Worker("devnet", r.getString("recipient"), devUsdc, r.getString("amountAtomic").toLong(), r.getString("reference"), r.getString("memo"), options, listOf(build))
        val link = "solana:${r.getString("recipient")}?amount=0.1&spl-token=$devUsdc&reference=${r.getString("reference")}&memo=${r.getString("memo")}"
        return Devnet(worker, FakeRpc(merchantPre = 0, amount = r.getString("amountAtomic").toLong()), link, devUsdc)
    }

    /** Wallet whose session behaviour is scripted; records the Worker calls seen when the session opened. */
    private class ScriptedWallet(val onOpen: suspend () -> Unit) : WalletSessions {
        var opened = 0
        override suspend fun <T> withSigner(payer: String, block: suspend (WalletSigner) -> T): T {
            opened++
            onOpen()
            return block(WalletSigner { tx -> tx.copyOf().also { for (i in 1..64) it[i] = 7 } })
        }
    }

    @Test
    fun walletSessionOpensOnlyAfterBuildAndDoesNoNetworkWork() = runBlocking {
        val d = devnet()
        val h = harness(d.worker, d.rpc)
        h.toRequest(d.link, Network.DEVNET)
        h.flow.review(payer, Network.DEVNET, d.usdc); h.flow.idle()
        var buildsAtOpen = -1
        var callsAtOpen = -1
        lateinit var wallet: ScriptedWallet
        wallet = ScriptedWallet { buildsAtOpen = d.worker.buildMints().size; callsAtOpen = d.worker.calls.size }
        val callsBefore = d.worker.calls.size
        h.flow.approve(wallet, payer, Network.DEVNET); h.flow.idle()

        assertTrue("done, got ${h.flow.state.value.stage}", h.flow.state.value.stage is PayStage.Done)
        assertEquals("fresh build happens before the wallet opens", 2, buildsAtOpen)
        assertEquals("exactly one Worker call (the fresh build) before the wallet", callsBefore + 1, callsAtOpen)
        assertEquals(1, wallet.opened)
        assertEquals(1, d.rpc.sendCalls)
    }

    @Test
    fun walletThatNeverAnswersTimesOutWithNothingSent() = runBlocking {
        val d = devnet()
        val h = harness(d.worker, d.rpc, walletTimeoutMs = 50)
        h.toRequest(d.link, Network.DEVNET)
        h.flow.review(payer, Network.DEVNET, d.usdc); h.flow.idle()
        h.flow.approve(ScriptedWallet { kotlinx.coroutines.awaitCancellation() }, payer, Network.DEVNET); h.flow.idle()

        val failed = h.flow.state.value.stage as PayStage.Failed
        assertEquals(FailureKind.WALLET_NO_RESPONSE, failed.view.kind)
        assertTrue(failed.view.actions.contains(StatusAction.REVIEW_AGAIN))
        assertFalse(failed.view.doNotPayAgain)
        assertEquals(0, d.rpc.sendCalls)
        assertEquals(AttemptState.REJECTED, h.journal.attempts(payer, Network.DEVNET).single().state)
    }

    @Test
    fun walletClosedBeforeSigningIsReportedAsClosedNotUnreachable() = runBlocking {
        val d = devnet()
        val h = harness(d.worker, d.rpc)
        h.toRequest(d.link, Network.DEVNET)
        h.flow.review(payer, Network.DEVNET, d.usdc); h.flow.idle()
        val closed = com.solanamobile.seekerconnect.SeekerConnectException(com.solanamobile.seekerconnect.SeekerConnectException.Code.SESSION_CLOSED, "The wallet session ended", null)
        h.flow.approve(ScriptedWallet { throw closed }, payer, Network.DEVNET); h.flow.idle()

        assertEquals(FailureKind.WALLET_CLOSED, (h.flow.state.value.stage as PayStage.Failed).view.kind)
        assertEquals(0, d.rpc.sendCalls)
        assertEquals(AttemptState.REJECTED, h.journal.attempts(payer, Network.DEVNET).single().state)
    }

    @Test
    fun stopWaitingReturnsToRequestAndClosesUnsignedAttempt() = runBlocking {
        val d = devnet()
        val h = harness(d.worker, d.rpc)
        h.toRequest(d.link, Network.DEVNET)
        h.flow.review(payer, Network.DEVNET, d.usdc); h.flow.idle()
        val inWallet = kotlinx.coroutines.CompletableDeferred<Unit>()
        h.flow.approve(ScriptedWallet { inWallet.complete(Unit); kotlinx.coroutines.awaitCancellation() }, payer, Network.DEVNET)
        inWallet.await()
        assertTrue(h.flow.state.value.stage is PayStage.Working)

        h.flow.cancelApprove(payer, Network.DEVNET); h.flow.idle()
        assertTrue("back to request, got ${h.flow.state.value.stage}", h.flow.state.value.stage is PayStage.Request)
        assertEquals(0, d.rpc.sendCalls)
        assertEquals(AttemptState.REJECTED, h.journal.attempts(payer, Network.DEVNET).single().state)
    }
}
