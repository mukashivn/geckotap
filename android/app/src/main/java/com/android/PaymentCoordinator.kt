package com.android

import kotlinx.coroutines.CancellationException

/** Phone-side RPC boundary (public, credential-free node). Implementations must throw on any transport/RPC failure. */
interface RpcClient {
    /** `getMultipleAccounts`; null entry = account does not exist. */
    suspend fun accounts(addresses: List<String>): List<RpcAccount?>

    /** Raw token amount of a token account. */
    suspend fun tokenBalance(tokenAccount: String): Long

    /** `simulateTransaction` (no sig verify, fresh blockhash) returning the post-state amount of [watchTokenAccount]. */
    suspend fun simulate(tx: ByteArray, watchTokenAccount: String): Simulation

    suspend fun blockHeight(): Long

    /** `sendTransaction`; returns the signature reported by the node. */
    suspend fun send(signedTx: ByteArray): String
}

class RpcAccount(val owner: String, val data: ByteArray)

/** [err] null = simulation succeeded; [watchedAmount] = token amount after execution. */
class Simulation(val err: String?, val watchedAmount: Long?, val unitsConsumed: Long)

class RpcException(message: String) : IllegalStateException(message)

/** The blockhash can no longer land: the transaction was definitely NOT broadcast (or cannot ever land). Safe to discard and rebuild. */
class BlockhashExpiredException(message: String) : IllegalStateException(message)

class QuoteExpiredBeforeBroadcastException : IllegalStateException("Quote expired before broadcast")

interface Clock {
    fun nowMs(): Long
    suspend fun delay(ms: Long)
}

object SystemClock : Clock {
    override fun nowMs() = System.currentTimeMillis()
    override suspend fun delay(ms: Long) = kotlinx.coroutines.delay(ms)
}

/** Wallet boundary: signs exactly the given unsigned transaction and returns the signed transaction bytes. */
fun interface WalletSigner {
    suspend fun sign(unsignedTx: ByteArray): ByteArray
}

/** Independent simulation could not be completed: signing is not allowed (no fallback to the builder's verdict). */
class SimulationUnavailableException(cause: Throwable) : IllegalStateException("independent simulation unavailable: ${cause.message}", cause)

/** Unsigned transaction as returned by the Worker builder, with its claims (all re-checked locally). */
class WorkerBuild(
    val unsignedTx: ByteArray,
    val lastValidBlockHeight: Long,
    val merchantAtaExists: Boolean,
    val invoiceId: String,
)

/** Fully verified and independently simulated payment. Only [PaymentCoordinator.verify] can create it, so signing needs a passed simulation. */
class VerifiedPayment internal constructor(
    val request: SolanaPay.TransferRequest,
    val expected: PaymentVerifier.Expected,
    val swap: SwapVerifier.SwapExpected?,
    val unsignedTx: ByteArray,
    val lastValidBlockHeight: Long,
    val invoiceId: String,
    val lookupTables: Map<String, List<String>>,
    val createsMerchantAta: Boolean,
    val priorityFeeLamports: Long,
    val computeUnitLimit: Long?,
    val instructionCount: Int,
    val quotedInAtomic: Long?,
    val maxInAtomic: Long?,
    val slippageBps: Int?,
    val swapOutAtomic: Long?,
    val lookupTableCount: Int,
    val simMerchantDelta: Long,
    val simUnitsConsumed: Long,
    /** Swap only: verified Jupiter route plan + resolved accounts (see [SwapVerifier.Summary.routeFingerprint]). */
    val routeFingerprint: String? = null,
)

class SignedPayment(
    val signedTx: ByteArray,
    val signature: String,
    val priorityFeeLamports: Long,
    val diff: List<String>,
    val signedAtMs: Long,
)

/**
 * Money path boundary. Fail closed:
 *  - phone-RPC simulation must succeed and show merchant delta == amount before a [VerifiedPayment] exists;
 *  - the wallet is only ever called from [sign], which requires a [VerifiedPayment];
 *  - the signed message is re-verified and compared with what was sent before the signature is accepted.
 */
class PaymentCoordinator(
    private val rpc: RpcClient,
    private val clock: Clock = SystemClock,
    private val priorityCapLamports: Long = DEFAULT_PRIORITY_CAP_LAMPORTS,
    private val log: (String) -> Unit = {},
) {
    private val b58: (ByteArray) -> String = PaymentVerifier::base58Encode

    suspend fun verify(build: WorkerBuild, req: SolanaPay.TransferRequest, payer: String, swap: SwapVerifier.SwapExpected?): VerifiedPayment {
        val parsed = V0Message.parseTransaction(build.unsignedTx)
        check(parsed.signatures.size == 1 && parsed.signatures[0].all { it == 0.toByte() }) { "Worker tx must be unsigned" }
        val expected = PaymentVerifier.Expected(payer, req.recipient, req.mint, USDC_DECIMALS, req.amountAtomic, req.reference, req.memo)

        // ALT contents from the phone's own RPC (independent of the Worker).
        val tables = MessageDecoder.decode(parsed.message).lookups.map { b58(it.tableKey) }
        val lookupTables = fetchLookupTables(tables)

        val createsAta: Boolean
        val priority: Long
        val cuLimit: Long?
        val ixCount: Int
        var swapSummary: SwapVerifier.Summary? = null
        if (swap != null) {
            val s = SwapVerifier.verify(parsed.message, expected, swap, lookupTables, b58)
            swapSummary = s
            createsAta = s.createsMerchantAta; priority = s.priorityFeeLamports; cuLimit = s.computeUnitLimit; ixCount = s.instructionCount
        } else {
            val s = PaymentVerifier.verify(parsed.message, expected, b58)
            createsAta = s.createsMerchantAta; priority = s.priorityFeeLamports; cuLimit = s.computeUnitLimit; ixCount = s.instructionCount
        }
        check(build.merchantAtaExists != createsAta) { "Worker says ATA exists=${build.merchantAtaExists} but tx createsAta=$createsAta" }

        val merchantAta = PaymentVerifier.associatedTokenAddress(req.recipient, req.mint)
        val sim = independentSimulation(build.unsignedTx, merchantAta, build.merchantAtaExists)
        check(sim.first == req.amountAtomic) { "independent simulation: merchant delta ${sim.first} != ${req.amountAtomic}" }
        check(priority <= priorityCapLamports) { "priority fee $priority > cap $priorityCapLamports" }
        log("VERIFIED build: ${if (swap != null) "swap" else "direct"} priority=$priority cuLimit=$cuLimit ixs=$ixCount createsAta=$createsAta " +
            "alts=${tables.size} simUnits=${sim.second} lastValid=${build.lastValidBlockHeight}" +
            (swapSummary?.let { " quotedIn=${it.quotedInAtomic} maxIn=${it.maxInAtomic} slip=${it.slippageBps} out=${it.swapOutAtomic} route=${it.routeFingerprint.take(12)}" } ?: ""))

        return VerifiedPayment(
            req, expected, swap, build.unsignedTx, build.lastValidBlockHeight, build.invoiceId, lookupTables, createsAta, priority, cuLimit, ixCount,
            swapSummary?.quotedInAtomic, swapSummary?.maxInAtomic, swapSummary?.slippageBps, swapSummary?.swapOutAtomic, swapSummary?.lookupTables?.size ?: 0,
            sim.first, sim.second, swapSummary?.routeFingerprint,
        )
    }

    /**
     * Asks the wallet to sign [v]. Refuses (wallet not called) when the fresh MAX input exceeds [approvedMaxInAtomic].
     * The signed message is re-verified and compared with the sent message; mismatch throws and the signature is dropped.
     * The fee recomputed from the SIGNED message must equal [approvedPriorityFeeLamports] (default: the reviewed fee):
     * a different or not computable fee throws, the signed bytes are dropped, nothing is sent and a new review is required.
     */
    suspend fun sign(
        v: VerifiedPayment,
        wallet: WalletSigner,
        approvedMaxInAtomic: Long,
        approvedPriorityFeeLamports: Long = v.priorityFeeLamports,
    ): SignedPayment {
        if (v.swap != null) {
            val maxIn = checkNotNull(v.maxInAtomic)
            check(maxIn <= approvedMaxInAtomic) { "REFRESH REFUSED: MAX $maxIn > approved cap $approvedMaxInAtomic (price moved); nothing signed. Prepare again and re-review" }
        }
        val signedTx = wallet.sign(v.unsignedTx)
        val sentMsg = V0Message.parseTransaction(v.unsignedTx).message
        val signed = V0Message.parseTransaction(signedTx)
        check(signed.signatures.size == 1 && signed.signatures[0].any { it != 0.toByte() }) { "wallet returned no signature" }
        val sig = b58(signed.signatures[0])
        val diff: List<String>
        val priority: Long
        var signedCu = ""
        try {
            if (v.swap != null) {
                diff = SwapVerifier.checkSignedAgainstSent(sentMsg, signed.message, v.lookupTables, b58)
                priority = SwapVerifier.verify(signed.message, v.expected, v.swap, v.lookupTables, b58).also {
                    signedCu = "cuLimit=${it.computeUnitLimit} cuPrice=${it.computeUnitPriceMicroLamports} ixs=${it.instructionCount}"
                }.priorityFeeLamports
            } else {
                diff = PaymentVerifier.checkSignedAgainstSent(sentMsg, signed.message, b58)
                priority = PaymentVerifier.verify(signed.message, v.expected, b58).also {
                    signedCu = "cuLimit=${it.computeUnitLimit} cuPrice=${it.computeUnitPriceMicroLamports} ixs=${it.instructionCount}"
                }.priorityFeeLamports
            }
        } catch (e: PaymentVerifier.VerificationException) {
            log("SIGNED REJECTED (not sent) sig=$sig ${e.message}")
            throw e
        }
        log("SIGNED by wallet: priority=$priority reviewed=$approvedPriorityFeeLamports built=${v.priorityFeeLamports} $signedCu walletChanges=$diff")
        if (priority != approvedPriorityFeeLamports) {
            log("SIGNED REJECTED (not sent) sig=$sig fee $priority != reviewed $approvedPriorityFeeLamports")
            throw PaymentVerifier.FeeChangedException(approvedPriorityFeeLamports, priority)
        }
        return SignedPayment(signedTx, sig, priority, diff, clock.nowMs())
    }

    suspend fun blocksLeft(lastValidBlockHeight: Long): Long = lastValidBlockHeight - rpc.blockHeight()

    /** Broadcasts the SAME signed bytes; retries only RPC-lag `BlockhashNotFound` while the blockhash can still be valid. */
    suspend fun send(signed: SignedPayment, lastValidBlockHeight: Long, canBroadcast: () -> Boolean = { true }): String {
        val left0 = blocksLeft(lastValidBlockHeight)
        log("SEND blocksLeft=$left0")
        if (left0 <= 0) throw BlockhashExpiredException("EXPIRED before send (blockhash too old by ${-left0} blocks): NOT sent, no funds spent. Prepare again.")
        repeat(SEND_ATTEMPTS) { attempt ->
            if (!canBroadcast()) {
                if (attempt == 0) throw QuoteExpiredBeforeBroadcastException()
                throw RpcException("Quote expired after RPC send attempt; check signature only")
            }
            try {
                val got = rpc.send(signed.signedTx)
                check(got == signed.signature) { "RPC returned different signature $got" }
                return got
            } catch (e: RpcException) {
                if (e.message?.contains("BlockhashNotFound") != true || attempt == SEND_ATTEMPTS - 1) throw e
                val left = blocksLeft(lastValidBlockHeight)
                if (left <= 0) throw BlockhashExpiredException("EXPIRED during send (blockhash too old): NOT landed, no funds spent. Prepare again.")
                log("SEND retry=${attempt + 1} BlockhashNotFound (RPC lag, $left blocks left); resending same signed tx")
                clock.delay(SEND_RETRY_DELAY_MS)
            }
        }
        error("unreachable")
    }

    private suspend fun fetchLookupTables(tables: List<String>): Map<String, List<String>> {
        if (tables.isEmpty()) return emptyMap()
        val accounts = rpc.accounts(tables)
        check(accounts.size == tables.size) { "ALT lookup returned ${accounts.size} accounts for ${tables.size} tables" }
        return tables.mapIndexed { i, t ->
            val acc = checkNotNull(accounts[i]) { "ALT $t not found" }
            check(acc.owner == ALT_PROGRAM) { "ALT $t wrong owner" }
            val data = acc.data
            check(data.size >= 56 && (data.size - 56) % 32 == 0) { "ALT $t malformed" }
            t to (56 until data.size step 32).map { b58(data.copyOfRange(it, it + 32)) }
        }.toMap()
    }

    /** Returns (merchant USDC delta, units consumed). Any RPC failure or failed simulation stops signing. */
    private suspend fun independentSimulation(tx: ByteArray, merchantAta: String, ataExists: Boolean): Pair<Long, Long> {
        val pre: Long
        val sim: Simulation
        // A flaky network (DNS, timeout, 429) must not force the user to start over: retry a few times, then stop signing.
        var last: Exception? = null
        var result: Pair<Long, Simulation>? = null
        for (attempt in 1..RPC_ATTEMPTS) {
            try {
                val p = if (ataExists) rpc.tokenBalance(merchantAta) else 0L
                result = p to rpc.simulate(tx, merchantAta)
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
                if (attempt < RPC_ATTEMPTS) clock.delay(RPC_RETRY_DELAY_MS)
            }
        }
        if (result == null) throw SimulationUnavailableException(last ?: IllegalStateException("no result"))
        pre = result.first
        sim = result.second
        check(sim.err == null) { "independent simulation failed: ${sim.err}" }
        val post = checkNotNull(sim.watchedAmount) { "independent simulation returned no merchant account state" }
        return (post - pre) to sim.unitsConsumed
    }

    companion object {
        const val ALT_PROGRAM = "AddressLookupTab1e1111111111111111111111111"
        const val USDC_DECIMALS = 6
        const val DEFAULT_PRIORITY_CAP_LAMPORTS = 10_000L
        private const val SEND_ATTEMPTS = 8
        private const val RPC_ATTEMPTS = 3
        private const val RPC_RETRY_DELAY_MS = 700L
        private const val SEND_RETRY_DELAY_MS = 1_500L
    }
}
