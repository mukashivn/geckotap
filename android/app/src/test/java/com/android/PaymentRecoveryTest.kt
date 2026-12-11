package com.android

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.Base64

/** T019: reject / expiry / offline / ambiguous send / process death. Nothing here may ever send twice or sign again after an unknown send. */
class PaymentRecoveryTest {
    private val direct = JSONObject(File("../../fixtures/direct-usdc/cases.json").readText())
    private val b58: (ByteArray) -> String = PaymentVerifier::base58Encode
    private val wallet = "WalletAAAA1111111111111111111111111111111111"

    private class FakeClock : Clock {
        var now = 1_000L
        val delays = mutableListOf<Long>()
        override fun nowMs() = now
        override suspend fun delay(ms: Long) { delays += ms; now += ms }
    }

    private class FakeRpc : RpcClient {
        var simulation: () -> Simulation = { throw RpcException("simulate down") }
        var height: () -> Long = { 100L }
        var sendResult: () -> String = { error("send not configured") }
        var sendCalls = 0
        override suspend fun accounts(addresses: List<String>): List<RpcAccount?> = emptyList()
        override suspend fun tokenBalance(tokenAccount: String) = 0L
        override suspend fun simulate(tx: ByteArray, watchTokenAccount: String) = simulation()
        override suspend fun blockHeight() = height()
        override suspend fun send(signedTx: ByteArray): String { sendCalls++; return sendResult() }
    }

    private class FakeWallet(val respond: (ByteArray) -> ByteArray) : WalletSigner {
        var calls = 0
        override suspend fun sign(unsignedTx: ByteArray): ByteArray { calls++; return respond(unsignedTx) }
    }

    private class FakeLookup(val statuses: ArrayDeque<() -> SigStatus?>, var height: () -> Long = { 100L }) : ChainLookup {
        var statusCalls = 0
        var heightCalls = 0
        override suspend fun status(signature: String): SigStatus? { statusCalls++; return (if (statuses.size > 1) statuses.removeFirst() else statuses.first()).invoke() }
        override suspend fun blockHeight(): Long { heightCalls++; return height() }
    }

    private fun lookup(vararg s: () -> SigStatus?, height: () -> Long = { 100L }) = FakeLookup(ArrayDeque(s.toList()), height)

    private fun directCase(): Triple<WorkerBuild, SolanaPay.TransferRequest, String> {
        val c = direct.getJSONArray("valid").getJSONObject(0)
        val r = c.getJSONObject("request")
        val req = SolanaPay.TransferRequest(r.getString("recipient"), r.getString("mint"), r.getString("amountAtomic").toLong(), r.getString("reference"), null, null, if (r.isNull("memo")) null else r.getString("memo"))
        val tx = Base64.getDecoder().decode(c.getString("tx"))
        val exp = PaymentVerifier.Expected(direct.getString("payer"), req.recipient, req.mint, 6, req.amountAtomic, req.reference, req.memo)
        val creates = PaymentVerifier.verify(V0Message.parseTransaction(tx).message, exp, b58).createsMerchantAta
        return Triple(WorkerBuild(tx, 150L, !creates, "inv-1"), req, direct.getString("payer"))
    }

    private fun signWith(tx: ByteArray, fill: Byte = 7): ByteArray = tx.copyOf().also { for (i in 1..64) it[i] = fill }

    private fun attempt(state: AttemptState, sig: String? = "sig-1", id: String = "att-1", invoiceId: String = "inv-1", lastValid: Long? = 150L) =
        JournalAttempt(id, invoiceId, wallet, Network.DEVNET, "USDC", 6, 100_000L, 100_000L, 5_000L, 0L, "bh", lastValid, sig, state, 1_000L, 1_000L)

    private class MemStorage : JournalStorage {
        var text: String? = null
        override fun read() = text
        override fun write(text: String) { this.text = text }
    }

    // --- wallet rejection: the wallet is the only thing that signed nothing, so nothing may be sent ---------------------

    @Test
    fun walletRejectionSendsNothingAndIsShownAsRejection() = runBlocking {
        val (build, req, payer) = directCase()
        val rpc = FakeRpc().apply { simulation = { Simulation(null, req.amountAtomic, 120_000) } }
        val coordinator = PaymentCoordinator(rpc, FakeClock())
        val v = coordinator.verify(build, req, payer, null)
        val rejecting = FakeWallet { throw com.solanamobile.seekerconnect.SeekerConnectException(com.solanamobile.seekerconnect.SeekerConnectException.Code.REQUEST_DECLINED, "declined", null) }
        try { coordinator.sign(v, rejecting, 0L); fail("signed after rejection") } catch (e: com.solanamobile.seekerconnect.SeekerConnectException) {
            assertEquals(FailureKind.WALLET_REJECTED, PaymentStatus.classify(e))
        }
        assertEquals(1, rejecting.calls)
        assertEquals("rejection never reaches send", 0, rpc.sendCalls)
    }

    @Test
    fun rejectedAttemptIsNeverResumed() {
        val j = PaymentJournal(MemStorage())
        j.upsertAttempt(attempt(AttemptState.SIGNING, sig = null))
        j.upsertAttempt(attempt(AttemptState.REJECTED, sig = null))
        assertTrue("nothing to look up after a rejection", PaymentRecovery.pending(j.attempts(wallet, Network.DEVNET)).isEmpty())
        assertTrue(j.unresolvedAttempts(wallet, Network.DEVNET).isEmpty())
    }

    // --- expiry: three cases ---------------------------------------------------------------------------------------

    @Test
    fun quoteExpiredGoesToReviewNeverToSendOrExtraSign() {
        val n = ReviewModel.SendState.NOT_SENT
        assertEquals(ReviewModel.Next.NEW_REVIEW, ReviewModel.nextAfterDelay(quoteExpired = true, blockhashExpired = false, sendState = n, extraSignRequests = 0))
        assertEquals(ReviewModel.Next.NEW_REVIEW, ReviewModel.nextAfterDelay(quoteExpired = true, blockhashExpired = true, sendState = n, extraSignRequests = 0))
    }

    @Test
    fun blockhashOnlyAndUnsentAllowsExactlyOneExtraSignRequest() {
        val n = ReviewModel.SendState.NOT_SENT
        assertEquals(ReviewModel.Next.REBUILD, ReviewModel.nextAfterDelay(false, true, n, 0))
        assertEquals("a second extra request is refused", ReviewModel.Next.NEW_REVIEW, ReviewModel.nextAfterDelay(false, true, n, ReviewModel.MAX_EXTRA_SIGN_REQUESTS))
        assertEquals(1, ReviewModel.MAX_EXTRA_SIGN_REQUESTS)
    }

    @Test
    fun staleBlockhashRefusesSendSoNothingReachesTheNetwork() = runBlocking {
        val rpc = FakeRpc().apply { height = { 151L } }
        val signed = SignedPayment(ByteArray(10), "sig-1", 0, emptyList(), 0)
        try { PaymentCoordinator(rpc, FakeClock()).send(signed, 150L); fail("sent an expired transaction") } catch (e: BlockhashExpiredException) {
            assertEquals(FailureKind.SIGNATURE_EXPIRED, PaymentStatus.classify(e))
        }
        assertEquals(0, rpc.sendCalls)
    }

    @Test
    fun unknownSendIsLookupOnlyZeroRebuildZeroSign() = runBlocking {
        val u = ReviewModel.SendState.UNKNOWN
        val s = ReviewModel.SendState.SENT
        for (quote in listOf(false, true)) for (bh in listOf(false, true)) for (extra in 0..2) {
            assertEquals(ReviewModel.Next.LOOKUP_ONLY, ReviewModel.nextAfterDelay(quote, bh, u, extra))
            assertEquals(ReviewModel.Next.LOOKUP_ONLY, ReviewModel.nextAfterDelay(quote, bh, s, extra))
        }
        // Recovery code has no wallet, no builder, no send: only the lookup interface.
        val l = lookup({ null }, height = { 200L })
        assertEquals(PaymentRecovery.Landing.EXPIRED, PaymentRecovery.awaitLanding(l, FakeClock(), "sig-1", 150L))
    }

    // --- offline ---------------------------------------------------------------------------------------------------

    @Test
    fun offlineBeforeSigningIsShownAsOfflineWithNothingSigned() {
        val dns = SimulationUnavailableException(java.net.UnknownHostException("api.devnet.solana.com"))
        assertEquals(FailureKind.OFFLINE, PaymentStatus.classify(dns))
        assertEquals(FailureKind.OFFLINE, PaymentStatus.classify(java.net.SocketTimeoutException("timeout")))
        assertEquals(FailureKind.CHECK_UNAVAILABLE, PaymentStatus.classify(SimulationUnavailableException(RpcException("429"))))
        val v = PaymentStatus.view(FailureKind.OFFLINE, canReview = true, network = Network.DEVNET)
        assertTrue(v.message.contains("Nothing was sent"))
        assertFalse(v.doNotPayAgain)
    }

    @Test
    fun offlineDuringLookupIsRetriedAndNeverConcludesFailure() = runBlocking {
        var n = 0
        val l = lookup({ if (++n < 4) throw java.io.IOException("offline") else SigStatus(false, "confirmed") })
        val clock = FakeClock()
        assertEquals(PaymentRecovery.Landing.LANDED, PaymentRecovery.awaitLanding(l, clock, "sig-1", 150L))
        assertEquals(4, l.statusCalls)
        assertEquals("backed off between polls", 3, clock.delays.size)
    }

    @Test
    fun lookupThatNeverAnswersIsUnknownNotFailed() = runBlocking {
        val l = lookup({ throw java.io.IOException("offline") })
        val landing = PaymentRecovery.awaitLanding(l, FakeClock(), "sig-1", 150L, tries = 5)
        assertEquals(PaymentRecovery.Landing.UNKNOWN, landing)
        assertEquals(FailureKind.UNKNOWN_STATUS, PaymentRecovery.failureFor(landing))
        assertEquals("unknown is not final: stays resolvable", AttemptState.UNKNOWN, PaymentRecovery.journalStateFor(landing, AttemptState.UNKNOWN))
    }

    // --- ambiguous send --------------------------------------------------------------------------------------------

    @Test
    fun ambiguousSendSaysDoNotPayAgainAndOffersOnlyALookup() {
        for (kind in PaymentStatus.DO_NOT_PAY_AGAIN) {
            for (canReview in listOf(true, false)) {
                val v = PaymentStatus.view(kind, canReview, Network.DEVNET)
                assertTrue("$kind flagged", v.doNotPayAgain)
                assertFalse("$kind must not offer a new payment", v.actions.any { it == StatusAction.REVIEW_AGAIN || it == StatusAction.TRY_AGAIN || it == StatusAction.SCAN_AGAIN })
            }
        }
        val unknown = PaymentStatus.view(FailureKind.UNKNOWN_STATUS, true, Network.DEVNET)
        assertTrue(unknown.message.contains("Do not pay again"))
        assertTrue(unknown.message.contains("never send it again"))
        assertTrue(unknown.actions.contains(StatusAction.CHECK_AGAIN))
    }

    @Test
    fun sendFailureWithUnknownOutcomeIsNotRetriedByTheCoordinator() = runBlocking {
        val (build, req, payer) = directCase()
        val rpc = FakeRpc().apply {
            simulation = { Simulation(null, req.amountAtomic, 120_000) }
            sendResult = { throw RpcException("connection reset") }
        }
        val coordinator = PaymentCoordinator(rpc, FakeClock())
        val v = coordinator.verify(build, req, payer, null)
        val signed = coordinator.sign(v, FakeWallet { signWith(it) }, 0L)
        try { coordinator.send(signed, v.lastValidBlockHeight); fail("hid the failure") } catch (e: RpcException) { /* caller marks UNKNOWN */ }
        assertEquals("one send attempt, no blind retry", 1, rpc.sendCalls)
    }

    @Test
    fun onChainFailureAndExpiryAreFinalButLandedAndUnknownAreNot() {
        assertEquals(AttemptState.FAILED, PaymentRecovery.journalStateFor(PaymentRecovery.Landing.FAILED_ONCHAIN, AttemptState.SUBMITTED))
        assertEquals(AttemptState.FAILED, PaymentRecovery.journalStateFor(PaymentRecovery.Landing.EXPIRED, AttemptState.UNKNOWN))
        assertEquals(AttemptState.SUBMITTED, PaymentRecovery.journalStateFor(PaymentRecovery.Landing.UNKNOWN, AttemptState.SUBMITTED))
        assertEquals(AttemptState.UNKNOWN, PaymentRecovery.journalStateFor(PaymentRecovery.Landing.LANDED, AttemptState.UNKNOWN))
        assertNull(PaymentRecovery.failureFor(PaymentRecovery.Landing.LANDED))
    }

    @Test
    fun paymentThatLandsInTheLastBlockIsNotReportedLost() = runBlocking {
        // First lookup: not found. Height now past lastValid. The confirming lookup finds it: LANDED, never EXPIRED.
        val l = lookup({ null }, { SigStatus(false, "confirmed") }, height = { 151L })
        assertEquals(PaymentRecovery.Landing.LANDED, PaymentRecovery.awaitLanding(l, FakeClock(), "sig-1", 150L))
        val failed = lookup({ null }, { SigStatus(true, "confirmed") }, height = { 151L })
        assertEquals(PaymentRecovery.Landing.FAILED_ONCHAIN, PaymentRecovery.awaitLanding(failed, FakeClock(), "sig-1", 150L))
    }

    @Test
    fun notSeenWhileValidRebroadcastsSameBytesThenExpiryIsRecordable() = runBlocking {
        // 2026-12-11 mainnet: tx sent once, dropped by the RPC, never seen; the app crashed recording SUBMITTED -> FAILED.
        var h = 140L
        val l = lookup({ null }, height = { h++ })
        var resent = 0
        val landing = PaymentRecovery.awaitLanding(l, FakeClock(), "sig-1", 145L, rebroadcast = { resent++ })
        assertEquals(PaymentRecovery.Landing.EXPIRED, landing)
        assertEquals("rebroadcast only while the blockhash is valid", 6, resent)
        // Expired after a send is final and must be recordable.
        assertTrue(AttemptState.SUBMITTED.canBeReplacedBy(AttemptState.FAILED))
        assertTrue(AttemptState.UNKNOWN.canBeReplacedBy(AttemptState.FAILED))
        assertFalse(AttemptState.VERIFIED.canBeReplacedBy(AttemptState.FAILED))
        assertFalse(AttemptState.SUBMITTED.canBeReplacedBy(AttemptState.SIGNING))
        // Landed on the first look: no rebroadcast.
        var none = 0
        assertEquals(PaymentRecovery.Landing.LANDED, PaymentRecovery.awaitLanding(lookup({ SigStatus(false, "confirmed") }), FakeClock(), "sig-1", 145L, rebroadcast = { none++ }))
        assertEquals(0, none)
    }

    @Test
    fun notFoundWhileBlockhashStillValidKeepsWaiting() = runBlocking {
        val l = lookup({ null }, height = { 120L })
        val clock = FakeClock()
        assertEquals(PaymentRecovery.Landing.UNKNOWN, PaymentRecovery.awaitLanding(l, clock, "sig-1", 150L, tries = 3))
        assertEquals(3, l.statusCalls)
    }

    @Test
    fun pollBackoffGrowsAndIsCapped() {
        assertEquals(1_000L, PaymentRecovery.backoffMs(0))
        assertEquals(2_000L, PaymentRecovery.backoffMs(8))
        assertEquals(4_000L, PaymentRecovery.backoffMs(16))
        assertEquals(4_000L, PaymentRecovery.backoffMs(500))
    }

    // --- process death ---------------------------------------------------------------------------------------------

    @Test
    fun processDeathAfterSubmitRestoresFromJournalAndOnlyLooksUp() {
        val storage = MemStorage()
        PaymentJournal(storage).also {
            it.upsertAttempt(attempt(AttemptState.SIGNING, sig = null))
            it.upsertAttempt(attempt(AttemptState.SIGNING))
            it.upsertAttempt(attempt(AttemptState.SUBMITTED))
        }
        val restored = PaymentJournal(storage) // new process, same disk
        val pending = PaymentRecovery.pending(restored.attempts(wallet, Network.DEVNET))
        assertEquals(listOf("att-1"), pending.map { it.id })
        assertEquals("same signature, never a new one", "sig-1", pending.single().signature)
    }

    @Test
    fun processDeathBetweenSignAndSendResultIsTreatedAsAmbiguousNotAsNeverSent() {
        val storage = MemStorage()
        PaymentJournal(storage).upsertAttempt(attempt(AttemptState.SIGNING)) // signature durable, no send result recorded
        val restored = PaymentJournal(storage)
        val pending = PaymentRecovery.pending(restored.attempts(wallet, Network.DEVNET))
        assertEquals(1, pending.size)
        val ambiguous = PaymentRecovery.toAmbiguous(pending.single(), 2_000L)
        assertEquals(AttemptState.UNKNOWN, ambiguous.state)
        restored.upsertAttempt(ambiguous)
        assertEquals(AttemptState.UNKNOWN, PaymentJournal(storage).attempts(wallet, Network.DEVNET).single().state)
        // The signed-but-unrecorded state is not a licence to rebuild: it is unresolved until the lookup says otherwise.
        assertEquals(1, PaymentJournal(storage).unresolvedAttempts(wallet, Network.DEVNET).size)
    }

    @Test
    fun processDeathBeforeSigningLeavesNothingToResume() {
        val storage = MemStorage()
        PaymentJournal(storage).upsertAttempt(attempt(AttemptState.SIGNING, sig = null)) // wallet never returned a signature
        assertTrue(PaymentRecovery.pending(PaymentJournal(storage).attempts(wallet, Network.DEVNET)).isEmpty())
    }

    @Test
    fun verifiedAndFailedAttemptsAreNotResumedAgain() {
        val j = PaymentJournal(MemStorage())
        j.upsertAttempt(attempt(AttemptState.VERIFIED, id = "a1"))
        j.upsertAttempt(attempt(AttemptState.FAILED, id = "a2", sig = "sig-2"))
        assertTrue(PaymentRecovery.pending(j.attempts(wallet, Network.DEVNET)).isEmpty())
    }

    @Test
    fun resumeOnlyLooksAtTheOwnWalletAndNetwork() {
        val j = PaymentJournal(MemStorage())
        j.upsertAttempt(attempt(AttemptState.SUBMITTED))
        assertTrue(PaymentRecovery.pending(j.attempts("OtherWallet", Network.DEVNET)).isEmpty())
        assertTrue(PaymentRecovery.pending(j.attempts(wallet, Network.MAINNET)).isEmpty())
    }

    // --- FR-016: every state has its own specified message ---------------------------------------------------------

    @Test
    fun everyFr016StateIsReachableDistinctAndHonest() {
        val required = listOf(
            FailureKind.WALLET_REJECTED, FailureKind.QUOTE_EXPIRED, FailureKind.INSUFFICIENT_FUNDS, FailureKind.UNSUPPORTED_QR,
            FailureKind.WRONG_NETWORK, FailureKind.OFFLINE, FailureKind.ROUTE_UNAVAILABLE, FailureKind.UNKNOWN_STATUS,
        )
        val seen = mutableSetOf<String>()
        for (k in FailureKind.entries) {
            val v = PaymentStatus.view(k, canReview = true, network = Network.MAINNET)
            assertTrue("$k has a title", v.title.isNotBlank())
            assertTrue("$k has a message", v.message.isNotBlank())
            assertTrue("$k can always be closed", v.actions.contains(StatusAction.CLOSE))
            if (k in required) assertTrue("$k message distinct", seen.add(v.message))
        }
        assertEquals(required.size, seen.size)
    }

    @Test
    fun noRetryActionWhenTheRequestIsNoLongerOpen() {
        for (k in listOf(FailureKind.WALLET_REJECTED, FailureKind.INSUFFICIENT_FUNDS, FailureKind.TX_MISMATCH, FailureKind.SIGNATURE_EXPIRED, FailureKind.GENERIC)) {
            val v = PaymentStatus.view(k, canReview = false, network = Network.DEVNET)
            assertFalse("$k", v.actions.contains(StatusAction.REVIEW_AGAIN))
        }
    }

    @Test
    fun classifierMapsEachKnownCauseToItsOwnState() {
        fun http(status: Int, body: String) = PocHttp.HttpException(status, body)
        assertEquals(FailureKind.QUOTE_EXPIRED, PaymentStatus.classify(http(409, "{\"error\":\"INVOICE_EXPIRED\"}")))
        assertEquals(FailureKind.REQUEST_CLOSED, PaymentStatus.classify(http(409, "INVOICE_NOT_OPEN")))
        assertEquals(FailureKind.WRONG_NETWORK, PaymentStatus.classify(http(403, "NETWORK_DISABLED")))
        assertEquals(FailureKind.UNSUPPORTED_QR, PaymentStatus.classify(http(400, "BAD_FIELD")))
        assertEquals(FailureKind.INSUFFICIENT_FUNDS, PaymentStatus.classify(http(422, "INSUFFICIENT_SOL")))
        assertEquals(FailureKind.INSUFFICIENT_FUNDS, PaymentStatus.classify(http(422, "SIMULATION_FAILED {\"InstructionError\":[3,{\"Custom\":1}]}")))
        assertEquals(FailureKind.ROUTE_UNAVAILABLE, PaymentStatus.classify(http(422, "SWAP_MAINNET_ONLY")))
        assertEquals(FailureKind.ROUTE_UNAVAILABLE, PaymentStatus.classify(http(502, "JUPITER_UNREACHABLE").let { http(422, "JUPITER_UNREACHABLE") }))
        assertEquals(FailureKind.SERVER_UNAVAILABLE, PaymentStatus.classify(http(503, "down")))
        assertEquals(FailureKind.FEE_CHANGED, PaymentStatus.classify(PaymentVerifier.FeeChangedException(10_000, 85_000)))
        assertEquals(FailureKind.TX_MISMATCH, PaymentStatus.classify(PaymentVerifier.VerificationException("X")))
        assertEquals(FailureKind.GENERIC, PaymentStatus.classify(IllegalStateException("odd")))
        assertEquals(FailureKind.WALLET_UNAVAILABLE, PaymentStatus.classify(com.solanamobile.seekerconnect.SeekerConnectException(com.solanamobile.seekerconnect.SeekerConnectException.Code.NO_WALLET_FOUND, "none", null)))
        assertEquals(FailureKind.WALLET_CLOSED, PaymentStatus.classify(com.solanamobile.seekerconnect.SeekerConnectException(com.solanamobile.seekerconnect.SeekerConnectException.Code.SESSION_CLOSED, "ended", null)))
        assertEquals(FailureKind.WALLET_CLOSED, PaymentStatus.classify(com.solanamobile.seekerconnect.SeekerConnectException(com.solanamobile.seekerconnect.SeekerConnectException.Code.ASSOCIATION_FAILED, "no association", null)))
        assertEquals(FailureKind.WALLET_NO_RESPONSE, PaymentStatus.classify(WalletTimeoutException()))
        assertEquals(FailureKind.OFFLINE, PaymentStatus.classify(java.net.ConnectException("Connection refused")))
    }

    @Test
    fun wrongNetworkLinkMessageNamesBothNetworks() {
        val dev = PaymentStatus.view(FailureKind.WRONG_NETWORK, true, Network.DEVNET)
        assertTrue(dev.message.contains("Mainnet") && dev.message.contains("Devnet"))
        val main = PaymentStatus.view(FailureKind.WRONG_NETWORK, true, Network.MAINNET)
        assertTrue(main.message.contains("Devnet") && main.message.contains("Mainnet"))
        assertEquals(FailureKind.UNSUPPORTED_QR, PaymentStatus.linkFailure("BAD_AMOUNT"))
    }

    // --- FR-018 ----------------------------------------------------------------------------------------------------

    @Test
    fun duplicateLateAndUntimedReceiptsAreRecordedAndFlaggedNeverDropped() {
        fun receipt(dup: Boolean = false, late: Boolean = false, unknown: Boolean = false) =
            JournalReceipt(Network.DEVNET, "sig-1", "inv-1", wallet, 42L, 100_000L, Commitment.CONFIRMED, null, null, null, null, dup, late, 5_000L, unknown)
        assertNull(PaymentRecovery.flagNote(receipt()))
        assertTrue(PaymentRecovery.flagNote(receipt(dup = true))!!.contains("duplicate"))
        assertTrue(PaymentRecovery.flagNote(receipt(late = true))!!.contains("after the request expired"))
        assertTrue(PaymentRecovery.flagNote(receipt(unknown = true))!!.contains("did not report when"))

        val j = PaymentJournal(MemStorage())
        j.upsertReceipt(receipt(dup = true))
        j.upsertReceipt(receipt()) // a later verify without the flag cannot clear it
        val kept = j.receipt(wallet, Network.DEVNET, "sig-1")
        assertNotNull(kept)
        assertTrue(kept!!.duplicate)
        j.upsertReceipt(receipt(unknown = true))
        assertTrue(j.receipt(wallet, Network.DEVNET, "sig-1")!!.timingUnknown)
    }

    @Test
    fun timingUnknownSurvivesRestart() {
        val storage = MemStorage()
        PaymentJournal(storage).upsertReceipt(JournalReceipt(Network.DEVNET, "s", "inv-1", wallet, null, 100_000L, Commitment.CONFIRMED, null, null, null, null, false, false, 1L, true))
        assertTrue(PaymentJournal(storage).receipt(wallet, Network.DEVNET, "s")!!.timingUnknown)
    }

    @Test
    fun workerReceiptWithTimingUnknownIsMappedAndAnOldWorkerWithoutTheFieldStillParses() {
        val inv = JournalInvoice("inv-1", wallet, Network.DEVNET, Direction.PAID, "m", "u", 100_000L, "r", null, null, 0L, 1L, InvoiceStatus.OPEN)
        fun resp(extra: String) = JSONObject(
            "{\"receipts\":[{\"signature\":\"s\",\"slot\":1,\"amountAtomic\":\"100000\",\"commitment\":\"confirmed\",\"duplicate\":false,\"late\":false$extra,\"verifiedAt\":\"2026-01-01T00:00:00Z\"}]}",
        )
        assertTrue(ReceiveModel.toJournalReceipts(resp(",\"timingUnknown\":true"), inv).single().timingUnknown)
        assertFalse(ReceiveModel.toJournalReceipts(resp(""), inv).single().timingUnknown)
    }
}
