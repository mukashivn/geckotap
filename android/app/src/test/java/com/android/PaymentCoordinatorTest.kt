package com.android

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.Base64

/** T003: injectable RPC / clock / wallet boundaries. Fixtures are shared with the verifier tests. */
class PaymentCoordinatorTest {
    private val direct = JSONObject(File("../../fixtures/direct-usdc/cases.json").readText())
    private val swapFx = JSONObject(File("../../fixtures/swap/cases.json").readText())
    private val b58: (ByteArray) -> String = PaymentVerifier::base58Encode

    private class FakeClock : Clock {
        var now = 1_000L
        val delays = mutableListOf<Long>()
        override fun nowMs() = now
        override suspend fun delay(ms: Long) { delays += ms; now += ms }
    }

    private class FakeRpc : RpcClient {
        var accountsResult: (List<String>) -> List<RpcAccount?> = { emptyList() }
        var balance: () -> Long = { 0L }
        var simulation: () -> Simulation = { throw RpcException("simulate down") }
        var height: () -> Long = { 100L }
        var sendResult: () -> String = { error("send not configured") }
        var accountCalls = 0
        var simulateCalls = 0
        var sendCalls = 0
        override suspend fun accounts(addresses: List<String>): List<RpcAccount?> { accountCalls++; return accountsResult(addresses) }
        override suspend fun tokenBalance(tokenAccount: String) = balance()
        override suspend fun simulate(tx: ByteArray, watchTokenAccount: String): Simulation { simulateCalls++; return simulation() }
        override suspend fun blockHeight() = height()
        override suspend fun send(signedTx: ByteArray): String { sendCalls++; return sendResult() }
    }

    private class FakeWallet(val respond: (ByteArray) -> ByteArray) : WalletSigner {
        var calls = 0
        override suspend fun sign(unsignedTx: ByteArray): ByteArray { calls++; return respond(unsignedTx) }
    }

    private fun txOf(c: JSONObject) = Base64.getDecoder().decode(c.getString("tx"))

    /** What a wallet returns: same message, non-zero signature. */
    private fun signWith(tx: ByteArray, fill: Byte = 7): ByteArray = tx.copyOf().also { for (i in 1..64) it[i] = fill }

    private fun directCase(i: Int): Triple<WorkerBuild, SolanaPay.TransferRequest, String> {
        val c = direct.getJSONArray("valid").getJSONObject(i)
        val r = c.getJSONObject("request")
        val req = SolanaPay.TransferRequest(
            r.getString("recipient"), r.getString("mint"), r.getString("amountAtomic").toLong(), r.getString("reference"),
            null, null, if (r.isNull("memo")) null else r.getString("memo"),
        )
        val tx = txOf(c)
        val exp = PaymentVerifier.Expected(direct.getString("payer"), req.recipient, req.mint, 6, req.amountAtomic, req.reference, req.memo)
        val creates = PaymentVerifier.verify(V0Message.parseTransaction(tx).message, exp, b58).createsMerchantAta
        return Triple(WorkerBuild(tx, 150L, !creates, "inv-direct-$i"), req, direct.getString("payer"))
    }

    private fun swapCase(i: Int): Triple<WorkerBuild, SolanaPay.TransferRequest, String> {
        val c = swapFx.getJSONArray("valid").getJSONObject(i)
        val req = SolanaPay.TransferRequest(
            swapFx.getString("recipient"), swapFx.getString("mint"), swapFx.getString("amountAtomic").toLong(), swapFx.getString("reference"),
            null, null, if (c.isNull("memo")) null else c.getString("memo"),
        )
        val tx = txOf(c)
        return Triple(WorkerBuild(tx, 150L, !c.getString("name").contains("ATA create"), "inv-swap-$i"), req, swapFx.getString("payer"))
    }

    private fun altAccounts(): (List<String>) -> List<RpcAccount?> = { tables ->
        val o = swapFx.getJSONObject("lookupTables")
        tables.map { t ->
            if (!o.has(t)) null else {
                val a = o.getJSONArray(t)
                val data = ByteArray(56 + 32 * a.length())
                for (k in 0 until a.length()) SolanaPay.base58Decode(a.getString(k))!!.copyInto(data, 56 + 32 * k)
                RpcAccount(PaymentCoordinator.ALT_PROGRAM, data)
            }
        }
    }

    private fun swapExpected(maxIn: Long = swapFx.getString("maxIn").toLong()) = SwapVerifier.SwapExpected(swapFx.getString("inputMint"), maxIn)

    private fun okSim(req: SolanaPay.TransferRequest, pre: Long = 5L) = Simulation(null, pre + req.amountAtomic, 120_000)

    @Test
    fun unavailableSimulationStopsSigningDirect() = runBlocking {
        val (build, req, payer) = directCase(0)
        val rpc = FakeRpc().apply { balance = { 5L }; simulation = { throw RpcException("simulate: HTTP 429") } }
        val wallet = FakeWallet { signWith(it) }
        try {
            PaymentCoordinator(rpc, FakeClock()).verify(build, req, payer, null)
            fail("verified without independent simulation")
        } catch (e: SimulationUnavailableException) {
            assertTrue(e.message!!.contains("unavailable"))
        }
        assertEquals("wallet must not be asked", 0, wallet.calls)
        assertEquals(0, rpc.sendCalls)
    }

    @Test
    fun transientRpcFailureIsRetriedThenVerified() = runBlocking {
        val (build, req, payer) = directCase(0)
        var calls = 0
        val rpc = FakeRpc().apply {
            simulation = { if (++calls < 3) throw RpcException("Unable to resolve host \"api.devnet.solana.com\"") else okSim(req, pre = 0L) }
        }
        val clock = FakeClock()
        val v = PaymentCoordinator(rpc, clock).verify(build, req, payer, null)
        assertEquals(3, rpc.simulateCalls)
        assertEquals(2, clock.delays.size)
        assertEquals(build.invoiceId, v.invoiceId)
    }

    @Test
    fun persistentRpcFailureStillStopsSigningAfterBoundedRetries() = runBlocking {
        val (build, req, payer) = directCase(0)
        val rpc = FakeRpc().apply { simulation = { throw RpcException("Unable to resolve host") } }
        try {
            PaymentCoordinator(rpc, FakeClock()).verify(build, req, payer, null)
            fail("verified without independent simulation")
        } catch (e: SimulationUnavailableException) {
            assertEquals(3, rpc.simulateCalls)
        }
    }

    @Test
    fun failedSimulationResultIsNotRetried() = runBlocking {
        val (build, req, payer) = directCase(0)
        val rpc = FakeRpc().apply { simulation = { Simulation("InstructionError", null, 0) } }
        try { PaymentCoordinator(rpc, FakeClock()).verify(build, req, payer, null); fail("accepted") } catch (e: IllegalStateException) { /* expected */ }
        assertEquals(1, rpc.simulateCalls)
    }

    @Test
    fun balanceReadFailureAlsoStopsSigning() = runBlocking {
        val (build, req, payer) = directCase(2) // merchant ATA exists -> pre-balance read is required
        val rpc = FakeRpc().apply { balance = { throw RpcException("getTokenAccountBalance down") }; simulation = { okSim(req) } }
        try {
            PaymentCoordinator(rpc, FakeClock()).verify(build, req, payer, null)
            fail("verified without pre-balance")
        } catch (e: SimulationUnavailableException) {
            assertEquals(0, rpc.simulateCalls)
        }
    }

    @Test
    fun failedSimulationOrMissingAccountStateRefused() = runBlocking {
        val (build, req, payer) = directCase(0)
        val failing = FakeRpc().apply { simulation = { Simulation("InstructionError", null, 0) } }
        try { PaymentCoordinator(failing, FakeClock()).verify(build, req, payer, null); fail("accepted failed simulation") } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("independent simulation failed"))
        }
        val noState = FakeRpc().apply { simulation = { Simulation(null, null, 1) } }
        try { PaymentCoordinator(noState, FakeClock()).verify(build, req, payer, null); fail("accepted missing state") } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("no merchant account state"))
        }
    }

    @Test
    fun merchantDeltaMustEqualAmountExactly() = runBlocking {
        val (build, req, payer) = directCase(0)
        for (delta in listOf(req.amountAtomic - 1, req.amountAtomic + 1, 0L)) {
            val rpc = FakeRpc().apply { simulation = { Simulation(null, delta, 1) } }
            try { PaymentCoordinator(rpc, FakeClock()).verify(build, req, payer, null); fail("delta $delta accepted") } catch (e: IllegalStateException) {
                assertTrue(e.message!!.contains("merchant delta"))
            }
        }
    }

    @Test
    fun directHappyPathSignsOnlyAfterSimulationAndVerifiesSignedMessage() = runBlocking {
        val (build, req, payer) = directCase(0)
        val rpc = FakeRpc().apply { simulation = { okSim(req, pre = 0L) } }
        val coordinator = PaymentCoordinator(rpc, FakeClock())
        val v = coordinator.verify(build, req, payer, null)
        assertEquals(req.amountAtomic, v.simMerchantDelta)
        val wallet = FakeWallet { signWith(it) }
        val signed = coordinator.sign(v, wallet, 0L)
        assertEquals(1, wallet.calls)
        assertEquals(b58(ByteArray(64) { 7 }), signed.signature)
        assertTrue(signed.diff.isEmpty())
        assertEquals(1_000L, signed.signedAtMs)
    }

    @Test
    fun walletReturningDifferentTransactionIsRejected() = runBlocking {
        val (build, req, payer) = directCase(0)
        val rpc = FakeRpc().apply { simulation = { okSim(req, pre = 0L) } }
        val coordinator = PaymentCoordinator(rpc, FakeClock())
        val v = coordinator.verify(build, req, payer, null)
        val other = direct.getJSONArray("invalid").getJSONObject(5) // extra SOL transfer to attacker
        val wallet = FakeWallet { signWith(txOf(other)) }
        try { coordinator.sign(v, wallet, 0L); fail("accepted tampered signed tx") } catch (e: PaymentVerifier.VerificationException) { /* expected */ }
        assertEquals(0, rpc.sendCalls)
    }

    @Test
    fun walletReturningUnsignedTransactionIsRejected() = runBlocking {
        val (build, req, payer) = directCase(0)
        val rpc = FakeRpc().apply { simulation = { okSim(req, pre = 0L) } }
        val coordinator = PaymentCoordinator(rpc, FakeClock())
        val v = coordinator.verify(build, req, payer, null)
        try { coordinator.sign(v, FakeWallet { it }, 0L); fail("accepted unsigned") } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("no signature"))
        }
    }

    @Test
    fun swapResolvesAltThroughInjectedRpcAndSimulates() = runBlocking {
        val (build, req, payer) = swapCase(0)
        val rpc = FakeRpc().apply { accountsResult = altAccounts(); balance = { 9L }; simulation = { okSim(req, 9L) } }
        val v = PaymentCoordinator(rpc, FakeClock()).verify(build, req, payer, swapExpected())
        assertEquals(1, rpc.accountCalls)
        assertTrue(v.lookupTables.isNotEmpty())
        assertEquals(swapFx.getString("quotedIn").toLong(), v.quotedInAtomic)
        assertEquals(swapFx.getString("maxIn").toLong(), v.maxInAtomic)
    }

    @Test
    fun swapAltMissingOrWrongOwnerStopsBeforeSimulation() = runBlocking {
        val (build, req, payer) = swapCase(0)
        val missing = FakeRpc().apply { accountsResult = { t -> t.map { null } }; simulation = { okSim(req) } }
        try { PaymentCoordinator(missing, FakeClock()).verify(build, req, payer, swapExpected()); fail("accepted missing ALT") } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("not found"))
        }
        assertEquals(0, missing.simulateCalls)
        val wrongOwner = FakeRpc().apply {
            accountsResult = { t -> altAccounts()(t).map { a -> a?.let { RpcAccount("11111111111111111111111111111111", it.data) } } }
            simulation = { okSim(req) }
        }
        try { PaymentCoordinator(wrongOwner, FakeClock()).verify(build, req, payer, swapExpected()); fail("accepted wrong owner") } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("wrong owner"))
        }
        assertEquals(0, wrongOwner.simulateCalls)
    }

    @Test
    fun swapWrongMaxInRejectedByVerifier() = runBlocking {
        val (build, req, payer) = swapCase(0)
        val rpc = FakeRpc().apply { accountsResult = altAccounts(); simulation = { okSim(req, 0L) } }
        try {
            PaymentCoordinator(rpc, FakeClock()).verify(build, req, payer, swapExpected(swapFx.getString("maxIn").toLong() - 1))
            fail("accepted wrong maxIn")
        } catch (e: PaymentVerifier.VerificationException) { /* expected */ }
        assertEquals(0, rpc.simulateCalls)
    }

    @Test
    fun swapRefusedWhenFreshMaxAboveApprovedCapAndWalletNotCalled() = runBlocking {
        val (build, req, payer) = swapCase(0)
        val rpc = FakeRpc().apply { accountsResult = altAccounts(); simulation = { okSim(req, 0L) } }
        val coordinator = PaymentCoordinator(rpc, FakeClock())
        val v = coordinator.verify(build, req, payer, swapExpected())
        val wallet = FakeWallet { signWith(it) }
        try { coordinator.sign(v, wallet, v.maxInAtomic!! - 1); fail("signed above cap") } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("REFRESH REFUSED"))
        }
        assertEquals(0, wallet.calls)
        // exactly at the cap is allowed (zero tolerance means no extra headroom is granted here)
        coordinator.sign(v, wallet, v.maxInAtomic!!)
        assertEquals(1, wallet.calls)
    }

    @Test
    fun verifiedSwapCannotBroadcastIfQuoteExpiredDuringFinalHeightCheck() = runBlocking {
        val (build, req, payer) = swapCase(0)
        val rpc = FakeRpc().apply { accountsResult = altAccounts(); simulation = { okSim(req, 0L) } }
        val coordinator = PaymentCoordinator(rpc, FakeClock())
        val v = coordinator.verify(build, req, payer, swapExpected())
        val signed = coordinator.sign(v, FakeWallet { signWith(it) }, checkNotNull(v.maxInAtomic))
        var quoteValid = true
        rpc.height = { quoteValid = false; 100L }
        try {
            coordinator.send(signed, v.lastValidBlockHeight, canBroadcast = { quoteValid })
            fail("broadcast an expired quote")
        } catch (_: QuoteExpiredBeforeBroadcastException) { /* not sent */ }
        assertEquals(0, rpc.sendCalls)
    }

    @Test
    fun quoteExpiryAfterFirstSendDoesNotIssueAnotherSend() = runBlocking {
        val clock = FakeClock()
        val rpc = FakeRpc().apply { sendResult = { throw RpcException("BlockhashNotFound") } }
        val signed = SignedPayment(ByteArray(10), "fixture", 0, emptyList(), 0)
        try {
            PaymentCoordinator(rpc, clock).send(signed, 150L, canBroadcast = { clock.nowMs() < 2_000L })
            fail("retry continued after expiry")
        } catch (e: RpcException) {
            assertTrue(e.message.orEmpty().contains("check signature only"))
        }
        assertEquals(1, rpc.sendCalls)
    }

    @Test
    fun sendRetriesBlockhashLagOnlyWhileValidAndKeepsSameBytes() = runBlocking {
        val clock = FakeClock()
        val sig = b58(ByteArray(64) { 7 })
        var attempts = 0
        val rpc = FakeRpc().apply {
            height = { 100L }
            sendResult = { if (++attempts < 3) throw RpcException("sendTransaction: BlockhashNotFound") else sig }
        }
        val signed = SignedPayment(ByteArray(10), sig, 0, emptyList(), 0)
        assertEquals(sig, PaymentCoordinator(rpc, clock).send(signed, 150L))
        assertEquals(3, rpc.sendCalls)
        assertEquals(listOf(1_500L, 1_500L), clock.delays)
    }

    @Test
    fun sendRefusedWhenExpiredBeforeOrDuringSend() = runBlocking {
        val signed = SignedPayment(ByteArray(10), "sig", 0, emptyList(), 0)
        val before = FakeRpc().apply { height = { 151L } }
        try { PaymentCoordinator(before, FakeClock()).send(signed, 150L); fail("sent expired") } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("EXPIRED before send"))
        }
        assertEquals(0, before.sendCalls)

        var h = 100L
        val during = FakeRpc().apply {
            height = { h }
            sendResult = { h = 151L; throw RpcException("BlockhashNotFound") }
        }
        try { PaymentCoordinator(during, FakeClock()).send(signed, 150L); fail("kept sending expired") } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("EXPIRED during send"))
        }
        assertEquals(1, during.sendCalls)
    }

    @Test
    fun sendFailsOnSignatureMismatchAndDoesNotRetryOtherErrors() = runBlocking {
        val signed = SignedPayment(ByteArray(10), "expected-sig", 0, emptyList(), 0)
        val mismatch = FakeRpc().apply { sendResult = { "other-sig" } }
        try { PaymentCoordinator(mismatch, FakeClock()).send(signed, 150L); fail("accepted other signature") } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("different signature"))
        }
        val other = FakeRpc().apply { sendResult = { throw RpcException("sendTransaction: custom program error 0x1") } }
        try { PaymentCoordinator(other, FakeClock()).send(signed, 150L); fail("swallowed") } catch (e: RpcException) { /* expected */ }
        assertEquals(1, other.sendCalls)
        assertFalse(other.sendCalls > 1)
    }
}
