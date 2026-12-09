package com.android

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64

/**
 * T012: review ceiling, full-precision display, stale blockhash, unauthorized mutations, exact merchant credit,
 * wallet-only tail (shared `fixtures/wallet-tail-vectors.json`) and fee rules, on direct and swap fixtures.
 */
class PaymentReviewTest {
    private val direct = JSONObject(File("../../fixtures/direct-usdc/cases.json").readText())
    private val swapFx = JSONObject(File("../../fixtures/swap/cases.json").readText())
    private val vectors = JSONObject(File("../../fixtures/wallet-tail-vectors.json").readText())
    private val b58: (ByteArray) -> String = PaymentVerifier::base58Encode

    // --- fixtures / fakes ---------------------------------------------------------------------------------------------

    private class FakeClock : Clock {
        override fun nowMs() = 1_000L
        override suspend fun delay(ms: Long) {}
    }

    private class FakeRpc : RpcClient {
        var accountsResult: (List<String>) -> List<RpcAccount?> = { emptyList() }
        var simulation: () -> Simulation = { throw RpcException("simulate down") }
        var height: () -> Long = { 100L }
        var sendCalls = 0
        override suspend fun accounts(addresses: List<String>) = accountsResult(addresses)
        override suspend fun tokenBalance(tokenAccount: String) = 0L
        override suspend fun simulate(tx: ByteArray, watchTokenAccount: String) = simulation()
        override suspend fun blockHeight() = height()
        override suspend fun send(signedTx: ByteArray): String { sendCalls++; error("send must not be reached") }
    }

    private class FakeWallet(val respond: (ByteArray) -> ByteArray) : WalletSigner {
        var calls = 0
        override suspend fun sign(unsignedTx: ByteArray): ByteArray { calls++; return respond(unsignedTx) }
    }

    private fun txOf(c: JSONObject) = Base64.getDecoder().decode(c.getString("tx"))
    private fun messageOf(tx: ByteArray) = V0Message.parseTransaction(tx).message
    private fun signedOf(message: ByteArray, fill: Byte = 7): ByteArray = V0Message.unsignedTransaction(message).also { for (i in 1..64) it[i] = fill }

    private fun directCase(i: Int = 0): Triple<WorkerBuild, SolanaPay.TransferRequest, String> {
        val c = direct.getJSONArray("valid").getJSONObject(i)
        val r = c.getJSONObject("request")
        val req = SolanaPay.TransferRequest(
            r.getString("recipient"), r.getString("mint"), r.getString("amountAtomic").toLong(), r.getString("reference"),
            null, null, if (r.isNull("memo")) null else r.getString("memo"),
        )
        val tx = txOf(c)
        val exp = PaymentVerifier.Expected(direct.getString("payer"), req.recipient, req.mint, 6, req.amountAtomic, req.reference, req.memo)
        val creates = PaymentVerifier.verify(messageOf(tx), exp, b58).createsMerchantAta
        return Triple(WorkerBuild(tx, 150L, !creates, "inv-direct-$i"), req, direct.getString("payer"))
    }

    private fun swapCase(i: Int = 0): Triple<WorkerBuild, SolanaPay.TransferRequest, String> {
        val c = swapFx.getJSONArray("valid").getJSONObject(i)
        val req = SolanaPay.TransferRequest(
            swapFx.getString("recipient"), swapFx.getString("mint"), swapFx.getString("amountAtomic").toLong(), swapFx.getString("reference"),
            null, null, if (c.isNull("memo")) null else c.getString("memo"),
        )
        return Triple(WorkerBuild(txOf(c), 150L, !c.getString("name").contains("ATA create"), "inv-swap-$i"), req, swapFx.getString("payer"))
    }

    private fun altTables(): Map<String, List<String>> = swapFx.getJSONObject("lookupTables").let { o ->
        o.keys().asSequence().associateWith { k -> o.getJSONArray(k).let { a -> List(a.length()) { a.getString(it) } } }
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

    private fun swapExpected() = SwapVerifier.SwapExpected(swapFx.getString("inputMint"), swapFx.getString("maxIn").toLong())
    private fun okSim(req: SolanaPay.TransferRequest) = Simulation(null, req.amountAtomic, 120_000)

    private fun directRpc(req: SolanaPay.TransferRequest) = FakeRpc().apply { simulation = { okSim(req) } }
    private fun swapRpc(req: SolanaPay.TransferRequest) = FakeRpc().apply { accountsResult = altAccounts(); simulation = { okSim(req) } }

    // --- message editing (what a wallet may do) -----------------------------------------------------------------------

    private fun le(v: Long, len: Int) = ByteArray(len) { ((v shr (8 * it)) and 0xFF).toByte() }

    private fun encode(d: MessageDecoder.Decoded): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x80); out.write(d.header.numRequiredSignatures); out.write(d.header.numReadonlySigned); out.write(d.header.numReadonlyUnsigned)
        out.write(V0Message.compactU16(d.staticKeys.size)); d.staticKeys.forEach(out::write)
        out.write(d.recentBlockhash)
        out.write(V0Message.compactU16(d.instructions.size))
        d.instructions.forEach { ix ->
            out.write(ix.programIdIndex); out.write(V0Message.compactU16(ix.accountIndexes.size)); ix.accountIndexes.forEach(out::write)
            out.write(V0Message.compactU16(ix.data.size)); out.write(ix.data)
        }
        out.write(V0Message.compactU16(d.lookups.size))
        d.lookups.forEach { l ->
            out.write(l.tableKey)
            out.write(V0Message.compactU16(l.writableIndexes.size)); l.writableIndexes.forEach(out::write)
            out.write(V0Message.compactU16(l.readonlyIndexes.size)); l.readonlyIndexes.forEach(out::write)
        }
        return out.toByteArray()
    }

    private fun isCb(d: MessageDecoder.Decoded, ix: MessageDecoder.Instruction) = b58(d.staticKeys[ix.programIdIndex]) == PaymentVerifier.COMPUTE_BUDGET_PROGRAM

    /** Wallet sets ComputeBudget price/limit: replaces existing instructions or prepends them when absent. */
    private fun withComputeBudget(message: ByteArray, price: Long, limit: Long): ByteArray {
        val d = MessageDecoder.decode(message)
        val hasCb = d.instructions.any { isCb(d, it) }
        if (hasCb) {
            val ixs = d.instructions.map { ix ->
                if (!isCb(d, ix)) ix else ix.copy(data = if (ix.data[0].toInt() == 3) byteArrayOf(3) + le(price, 8) else byteArrayOf(2) + le(limit, 4))
            }
            return encode(d.copy(instructions = ixs))
        }
        val cb = SolanaPay.base58Decode(PaymentVerifier.COMPUTE_BUDGET_PROGRAM)!!
        val n = d.staticKeys.size
        val pre = listOf(
            MessageDecoder.Instruction(n, emptyList(), byteArrayOf(3) + le(price, 8)),
            MessageDecoder.Instruction(n, emptyList(), byteArrayOf(2) + le(limit, 4)),
        )
        return encode(d.copy(header = d.header.copy(numReadonlyUnsigned = d.header.numReadonlyUnsigned + 1), staticKeys = d.staticKeys + listOf(cb), instructions = pre + d.instructions))
    }

    /** Wallet appends a ComputeBudget instruction of an unsupported kind (RequestHeapFrame): the fee is not computable. */
    private fun withUnsupportedComputeBudget(message: ByteArray): ByteArray {
        val d = MessageDecoder.decode(message)
        val idx = d.instructions.first { isCb(d, it) }.programIdIndex
        return encode(d.copy(instructions = listOf(MessageDecoder.Instruction(idx, emptyList(), byteArrayOf(1) + le(32_768, 4))) + d.instructions))
    }

    // --- review ceiling -----------------------------------------------------------------------------------------------

    private val approved = ReviewModel.Terms(
        recipient = "RecipientAddr", mint = "UsdcMint", amountAtomic = 10_001L, inputMint = "InputMint",
        maxInAtomic = 1_703_069L, feeLamports = 2_280L, rentLamports = 2_039_280L,
    )

    @Test
    fun ceilingEqualOrLowerPassesAndOneAtomicUnitAboveRequiresReReview() {
        assertFalse(ReviewModel.requiresReReview(approved, approved))
        assertFalse(ReviewModel.requiresReReview(approved, approved.copy(maxInAtomic = approved.maxInAtomic!! - 1)))
        assertTrue(ReviewModel.requiresReReview(approved, approved.copy(maxInAtomic = approved.maxInAtomic!! + 1)))
    }

    @Test
    fun changedFeeRentRecipientAmountMintOrInputRequiresReReview() {
        assertTrue(ReviewModel.requiresReReview(approved, approved.copy(feeLamports = approved.feeLamports + 1)))
        assertTrue(ReviewModel.requiresReReview(approved, approved.copy(feeLamports = approved.feeLamports - 1)))
        assertTrue(ReviewModel.requiresReReview(approved, approved.copy(rentLamports = approved.rentLamports + 1)))
        assertTrue(ReviewModel.requiresReReview(approved, approved.copy(rentLamports = 0)))
        assertTrue(ReviewModel.requiresReReview(approved, approved.copy(recipient = "Other")))
        assertTrue(ReviewModel.requiresReReview(approved, approved.copy(amountAtomic = approved.amountAtomic + 1)))
        assertTrue(ReviewModel.requiresReReview(approved, approved.copy(mint = "OtherMint")))
        assertTrue(ReviewModel.requiresReReview(approved, approved.copy(inputMint = "OtherInput")))
        assertTrue(ReviewModel.requiresReReview(approved, approved.copy(maxInAtomic = null)))
    }

    @Test
    fun directPathHasNoMaxInputAndEqualTermsPass() {
        val d = approved.copy(maxInAtomic = null, inputMint = approved.mint)
        assertFalse(ReviewModel.requiresReReview(d, d))
    }

    // --- display / stale ----------------------------------------------------------------------------------------------

    @Test
    fun fullPrecisionAmountIsNeverRoundedOnReview() {
        assertEquals("0.010001", ReviewModel.display(10_001))
        assertEquals("0.01", ReviewModel.display(10_000))
        assertEquals("19.999999", ReviewModel.display(19_999_999))
        assertEquals("20", ReviewModel.display(20_000_000))
        assertEquals("0.000001", ReviewModel.display(1))
    }

    @Test
    fun staleBlockhashIsDetectedAndSendIsRefused() = runBlocking {
        assertTrue(ReviewModel.isStale(0))
        assertTrue(ReviewModel.isStale(-5))
        assertFalse(ReviewModel.isStale(1))
        val rpc = FakeRpc().apply { height = { 151L } }
        val coordinator = PaymentCoordinator(rpc, FakeClock())
        assertEquals(-1L, coordinator.blocksLeft(150L))
        val signed = SignedPayment(ByteArray(10), "sig", 0, emptyList(), 0)
        try { coordinator.send(signed, 150L); fail("sent with stale blockhash") } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("EXPIRED before send")) }
        assertEquals(0, rpc.sendCalls)
    }

    @Test
    fun threeCaseExpiryRule() {
        val n = ReviewModel.SendState.NOT_SENT
        assertEquals(ReviewModel.Next.PROCEED, ReviewModel.nextAfterDelay(false, false, n, 0))
        assertEquals(ReviewModel.Next.NEW_REVIEW, ReviewModel.nextAfterDelay(true, false, n, 0))
        assertEquals(ReviewModel.Next.NEW_REVIEW, ReviewModel.nextAfterDelay(true, true, n, 0))
        assertEquals(ReviewModel.Next.REBUILD, ReviewModel.nextAfterDelay(false, true, n, 0))
        assertEquals("at most one more sign request", ReviewModel.Next.NEW_REVIEW, ReviewModel.nextAfterDelay(false, true, n, 1))
        for (s in listOf(ReviewModel.SendState.SENT, ReviewModel.SendState.UNKNOWN)) {
            for (quote in listOf(false, true)) for (bh in listOf(false, true)) {
                assertEquals("never re-sign when send state is $s", ReviewModel.Next.LOOKUP_ONLY, ReviewModel.nextAfterDelay(quote, bh, s, 0))
            }
        }
    }

    // --- unauthorized mutations ---------------------------------------------------------------------------------------

    @Test
    fun directSignedTxWithUnauthorizedMutationsIsRejectedAndNeverSent() = runBlocking {
        val (build, req, payer) = directCase(0)
        val rpc = directRpc(req)
        val coordinator = PaymentCoordinator(rpc, FakeClock())
        val v = coordinator.verify(build, req, payer, null)
        // Only fixtures whose transaction differs from the reviewed one are wallet mutations (the others differ in the expected QR terms).
        val invalid = direct.getJSONArray("invalid")
        var checked = 0
        for (i in 0 until invalid.length()) {
            val c = invalid.getJSONObject(i)
            if (c.getString("tx") == direct.getJSONArray("valid").getJSONObject(0).getString("tx")) continue
            val wallet = FakeWallet { signedOf(messageOf(txOf(c))) }
            try { coordinator.sign(v, wallet, 0L); fail("accepted ${c.getString("name")}") } catch (e: PaymentVerifier.VerificationException) { checked++ }
            assertEquals(1, wallet.calls)
        }
        assertTrue("expected several mutated transactions, got $checked", checked >= 4)
        assertEquals(0, rpc.sendCalls)
    }

    @Test
    fun swapSignedTxWithUnauthorizedMutationsIsRejectedAndNeverSent() = runBlocking {
        val (build, req, payer) = swapCase(0)
        val rpc = swapRpc(req)
        val coordinator = PaymentCoordinator(rpc, FakeClock())
        val v = coordinator.verify(build, req, payer, swapExpected())
        val invalid = swapFx.getJSONArray("invalid")
        for (i in 0 until invalid.length()) {
            val wallet = FakeWallet { signedOf(messageOf(txOf(invalid.getJSONObject(i)))) }
            try { coordinator.sign(v, wallet, v.maxInAtomic!!); fail("accepted ${invalid.getJSONObject(i).getString("name")}") } catch (e: IllegalStateException) { /* VerificationException or check() */ }
        }
        assertEquals(0, rpc.sendCalls)
    }

    // --- exact merchant credit ----------------------------------------------------------------------------------------

    @Test
    fun merchantCreditMustEqualReviewedAmountExactlyOnBothPaths() = runBlocking {
        val (db, dreq, dpayer) = directCase(0)
        val (sb, sreq, spayer) = swapCase(0)
        for (delta in listOf(-1L, 1L)) {
            val d = FakeRpc().apply { simulation = { Simulation(null, dreq.amountAtomic + delta, 1) } }
            try { PaymentCoordinator(d, FakeClock()).verify(db, dreq, dpayer, null); fail("direct delta $delta accepted") } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("merchant delta")) }
            val s = FakeRpc().apply { accountsResult = altAccounts(); simulation = { Simulation(null, sreq.amountAtomic + delta, 1) } }
            try { PaymentCoordinator(s, FakeClock()).verify(sb, sreq, spayer, swapExpected()); fail("swap delta $delta accepted") } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("merchant delta")) }
        }
        val v = PaymentCoordinator(directRpc(dreq), FakeClock()).verify(db, dreq, dpayer, null)
        assertEquals(dreq.amountAtomic, v.simMerchantDelta)
    }

    // --- wallet-only tail vectors (shared with the Worker verifier, T018) ---------------------------------------------

    private class Base(val build: WorkerBuild, val req: SolanaPay.TransferRequest, val payer: String, val swap: Boolean)

    private fun base(name: String, index: Int): Base = when (name) {
        "direct" -> directCase(index).let { Base(it.first, it.second, it.third, false) }
        "swap" -> swapCase(index).let { Base(it.first, it.second, it.third, true) }
        else -> error("unknown base $name")
    }

    /** Runs the same two checks the coordinator runs on a wallet-signed message. Returns the fee recomputed from the signed message. */
    private fun checkSigned(b: Base, signedMessage: ByteArray): Long {
        val sent = messageOf(b.build.unsignedTx)
        val exp = PaymentVerifier.Expected(b.payer, b.req.recipient, b.req.mint, 6, b.req.amountAtomic, b.req.reference, b.req.memo)
        return if (b.swap) {
            SwapVerifier.checkSignedAgainstSent(sent, signedMessage, altTables(), b58)
            SwapVerifier.verify(signedMessage, exp, swapExpected(), altTables(), b58).priorityFeeLamports
        } else {
            PaymentVerifier.checkSignedAgainstSent(sent, signedMessage, b58)
            PaymentVerifier.verify(signedMessage, exp, b58).priorityFeeLamports
        }
    }

    @Test
    fun acceptedWalletTailVectorsPass() {
        val list = vectors.getJSONArray("accept")
        assertTrue(list.length() >= 8)
        val failures = mutableListOf<String>()
        for (i in 0 until list.length()) {
            val v = list.getJSONObject(i)
            val b = base(v.getString("base"), v.getInt("baseIndex"))
            try { checkSigned(b, Base64.getDecoder().decode(v.getString("signedMessage"))) } catch (e: Exception) { failures += "${v.getString("name")}: ${e.message}" }
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    @Test
    fun rejectedWalletTailVectorsFailWithExpectedCode() {
        val list = vectors.getJSONArray("reject")
        assertTrue(list.length() >= 10)
        val failures = mutableListOf<String>()
        for (i in 0 until list.length()) {
            val v = list.getJSONObject(i)
            val b = base(v.getString("base"), v.getInt("baseIndex"))
            try {
                checkSigned(b, Base64.getDecoder().decode(v.getString("signedMessage")))
                failures += "${v.getString("name")}: accepted"
            } catch (e: PaymentVerifier.VerificationException) {
                if (e.code != v.getString("code")) failures += "${v.getString("name")}: ${e.code} != ${v.getString("code")} (${e.message})"
            }
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    @Test
    fun rejectedTailVectorsNeverReachSendThroughTheCoordinator() = runBlocking {
        val list = vectors.getJSONArray("reject")
        for (i in 0 until list.length()) {
            val v = list.getJSONObject(i)
            val b = base(v.getString("base"), v.getInt("baseIndex"))
            val rpc = if (b.swap) swapRpc(b.req) else directRpc(b.req)
            val coordinator = PaymentCoordinator(rpc, FakeClock())
            val verified = coordinator.verify(b.build, b.req, b.payer, if (b.swap) swapExpected() else null)
            val signed = signedOf(Base64.getDecoder().decode(v.getString("signedMessage")))
            try { coordinator.sign(verified, FakeWallet { signed }, verified.maxInAtomic ?: 0L); fail("accepted ${v.getString("name")}") } catch (e: PaymentVerifier.VerificationException) { /* expected */ }
            assertEquals(0, rpc.sendCalls)
        }
    }

    // --- fee rules ----------------------------------------------------------------------------------------------------

    private suspend fun swapVerified(): Pair<PaymentCoordinator, VerifiedPayment> {
        val (build, req, payer) = swapCase(0)
        val coordinator = PaymentCoordinator(swapRpc(req), FakeClock())
        return coordinator to coordinator.verify(build, req, payer, swapExpected())
    }

    @Test
    fun swapFeeUnchangedAfterWalletComputeBudgetEditIsAccepted() = runBlocking {
        val (coordinator, v) = swapVerified()
        assertEquals(2_280L, v.priorityFeeLamports)
        // price 40_000 µlamports x 57_000 units = 2_280 lamports: same fee, different parameters
        val wallet = FakeWallet { signedOf(withComputeBudget(messageOf(v.unsignedTx), 40_000, 57_000)) }
        val signed = coordinator.sign(v, wallet, v.maxInAtomic!!)
        assertEquals(2_280L, signed.priorityFeeLamports)
        assertEquals(1, wallet.calls)
    }

    @Test
    fun swapFeeOneLamportHigherIsRejectedAndNothingIsSent() = runBlocking {
        val (coordinator, v) = swapVerified()
        // 20_001 µlamports x 114_000 units = 2_280.114 -> 2_281 lamports
        val wallet = FakeWallet { signedOf(withComputeBudget(messageOf(v.unsignedTx), 20_001, 114_000)) }
        try { coordinator.sign(v, wallet, v.maxInAtomic!!); fail("accepted fee +1 lamport") } catch (e: PaymentVerifier.FeeChangedException) {
            assertEquals(2_280L, e.reviewedLamports)
            assertEquals(2_281L, e.observedLamports)
        }
    }

    @Test
    fun swapFeeNotComputableIsRejected() = runBlocking {
        val (coordinator, v) = swapVerified()
        val wallet = FakeWallet { signedOf(withUnsupportedComputeBudget(messageOf(v.unsignedTx))) }
        try { coordinator.sign(v, wallet, v.maxInAtomic!!); fail("accepted uncomputable fee") } catch (e: PaymentVerifier.VerificationException) {
            assertEquals("COMPUTE_BUDGET_POLICY", e.code)
        }
    }

    @Test
    fun directFeeRules() = runBlocking {
        val (build, req, payer) = directCase(0)
        val coordinator = PaymentCoordinator(directRpc(req), FakeClock())
        val v = coordinator.verify(build, req, payer, null)
        assertEquals(0L, v.priorityFeeLamports)
        // wallet adds ComputeBudget with price 0: fee unchanged (0)
        val same = coordinator.sign(v, FakeWallet { signedOf(withComputeBudget(messageOf(v.unsignedTx), 0, 200_000)) }, 0L)
        assertEquals(0L, same.priorityFeeLamports)
        // Phantom-like rewrite: 375_000 µlamports x 200_000 units = 75_000 lamports -> new review
        try { coordinator.sign(v, FakeWallet { signedOf(withComputeBudget(messageOf(v.unsignedTx), 375_000, 200_000)) }, 0L); fail("accepted fee 75000 vs reviewed 0") } catch (e: PaymentVerifier.FeeChangedException) {
            assertEquals(0L, e.reviewedLamports)
            assertEquals(75_000L, e.observedLamports)
        }
        // a fee the payer approved explicitly is accepted
        val approvedFee = coordinator.sign(v, FakeWallet { signedOf(withComputeBudget(messageOf(v.unsignedTx), 375_000, 200_000)) }, 0L, approvedPriorityFeeLamports = 75_000L)
        assertEquals(75_000L, approvedFee.priorityFeeLamports)
        try { coordinator.sign(v, FakeWallet { signedOf(withUnsupportedComputeBudget(withComputeBudget(messageOf(v.unsignedTx), 0, 200_000))) }, 0L); fail("accepted uncomputable") } catch (e: PaymentVerifier.VerificationException) {
            assertEquals("COMPUTE_BUDGET_POLICY", e.code)
        }
    }
}
