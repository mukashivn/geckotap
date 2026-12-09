package com.android

import java.math.BigInteger

/**
 * Fail-closed policy for the Stage C swap path (ADR-003/005/009): one v0 tx that swaps the payer's
 * input token to USDC via Jupiter V1 `shared_accounts_exact_out_route` and then transfers EXACTLY A
 * USDC to the merchant as the last instruction.
 *
 * Address lookup tables are resolved with contents the APP fetched from its own RPC (never trusted
 * from the Worker). Program ids must be static keys (v0 rule), so the program allowlist is exact.
 *
 * Trust boundary: the Jupiter program itself is trusted to honour its route args; we bound the args
 * (out >= A, max input, no platform fee) and the payer-owned accounts it touches.
 */
object SwapVerifier {
    const val JUPITER_V6 = "JUP6LkbZbjS1jKKwapdHNy74zcZ3tLUZoi5QNyVTaV4"
    const val NATIVE_MINT = "So11111111111111111111111111111111111111112"
    private const val TOKEN = PaymentVerifier.TOKEN_PROGRAM
    private const val ATA = PaymentVerifier.ATA_PROGRAM
    private const val MEMO = PaymentVerifier.MEMO_PROGRAM
    private const val CB = PaymentVerifier.COMPUTE_BUDGET_PROGRAM
    private const val SYSTEM = PaymentVerifier.SYSTEM_PROGRAM
    private val ALLOWED = setOf(TOKEN, ATA, MEMO, CB, SYSTEM, JUPITER_V6)

    /**
     * Lighthouse assertion program. Phantom appends Lighthouse "guard" instructions AFTER our last
     * instruction when signing (observed C5 attempt 7: 2 asserts on payer lamports / payer USDC ATA).
     * They only assert state and make the tx fail otherwise. Accepted only as a trailing block of at most
     * [MAX_LIGHTHOUSE] instructions whose accounts are all the payer or the payer's own token accounts.
     */
    const val LIGHTHOUSE = "L2TExMFKdjpN9kozasaurPirfHy9P8sbXoAN1qA3S95"
    private const val MAX_LIGHTHOUSE = 4

    /** Number of trailing Lighthouse instructions (0 if none). Throws if Lighthouse appears elsewhere or touches other accounts. */
    private fun lighthouseTail(res: Resolved, payerAccounts: Set<String>?): Int {
        val ixs = res.d.instructions
        val isLh = ixs.map { it.programIdIndex < res.nStatic && res.keys[it.programIdIndex] == LIGHTHOUSE }
        var k = 0
        while (k < ixs.size && isLh[ixs.size - 1 - k]) k++
        if (isLh.subList(0, ixs.size - k).any { it }) fail("LIGHTHOUSE_POLICY", "not trailing")
        if (k > MAX_LIGHTHOUSE) fail("LIGHTHOUSE_POLICY", "count $k")
        if (payerAccounts != null) for (ix in ixs.takeLast(k)) {
            val a = ix.accountIndexes.map { res.keys.getOrNull(it) ?: fail("MALFORMED", "account index $it") }
            if (a.isEmpty() || a.any { it !in payerAccounts }) fail("LIGHTHOUSE_POLICY", "accounts")
        }
        return k
    }

    /** sha256("global:shared_accounts_exact_out_route")[0..8] */
    private val EXACT_OUT_ROUTE = byteArrayOf(0xb0.toByte(), 0xd1.toByte(), 0x69, 0xa8.toByte(), 0x9a.toByte(), 0x7d, 0x45, 0x3e)

    data class SwapExpected(val inputMint: String, val maxInAtomic: Long)

    data class Summary(
        val blockhash: String,
        val inputMint: String,
        val quotedInAtomic: Long,
        val maxInAtomic: Long,
        val slippageBps: Int,
        val swapOutAtomic: Long,
        val createsMerchantAta: Boolean,
        val computeUnitLimit: Long?,
        val computeUnitPriceMicroLamports: Long?,
        val priorityFeeLamports: Long,
        val instructionCount: Int,
        val lookupTables: List<String>,
    )

    private fun fail(code: String, detail: String? = null): Nothing = throw PaymentVerifier.VerificationException(code, detail)

    /** Static keys + ALT-loaded keys in runtime order (all writable lookups, then all readonly). */
    class Resolved(val keys: List<String>, val nStatic: Int, val nLoadedWritable: Int, val d: MessageDecoder.Decoded)

    fun resolve(message: ByteArray, lookupTables: Map<String, List<String>>, b58: (ByteArray) -> String): Resolved {
        val d = try { MessageDecoder.decode(message) } catch (x: IllegalArgumentException) { fail("MALFORMED", x.message) }
        if (d.version != 0) fail("MALFORMED", "not v0")
        val static = d.staticKeys.map(b58)
        val w = mutableListOf<String>()
        val r = mutableListOf<String>()
        for (l in d.lookups) {
            val table = lookupTables[b58(l.tableKey)] ?: fail("ALT_NOT_LOADED", b58(l.tableKey))
            l.writableIndexes.forEach { w += table.getOrNull(it) ?: fail("MALFORMED", "ALT index $it") }
            l.readonlyIndexes.forEach { r += table.getOrNull(it) ?: fail("MALFORMED", "ALT index $it") }
        }
        return Resolved(static + w + r, static.size, w.size, d)
    }

    fun verify(
        message: ByteArray,
        e: PaymentVerifier.Expected,
        s: SwapExpected,
        lookupTables: Map<String, List<String>>,
        b58: (ByteArray) -> String,
    ): Summary {
        val res = resolve(message, lookupTables, b58)
        val d = res.d
        val keys = res.keys
        val h = d.header
        val n = res.nStatic
        if (h.numRequiredSignatures != 1 || h.numReadonlySigned != 0) fail("SIGNER_POLICY", "${h.numRequiredSignatures}/${h.numReadonlySigned}")
        if (keys[0] != e.payer) fail("PAYER_MISMATCH")
        if (keys.subList(0, n).toSet().size != n) fail("MALFORMED", "duplicate static keys")
        fun key(i: Int) = keys.getOrNull(i) ?: fail("MALFORMED", "account index $i")
        fun writable(i: Int) = when {
            i >= n -> i < n + res.nLoadedWritable
            i < h.numRequiredSignatures -> i < h.numRequiredSignatures - h.numReadonlySigned
            else -> i < n - h.numReadonlyUnsigned
        }
        if (s.inputMint == e.mint) fail("SWAP_POLICY", "input is USDC")

        // Program allowlist (program ids are always static in v0).
        val payerUsdcAta = PaymentVerifier.associatedTokenAddress(e.payer, e.mint)
        val merchantAta = PaymentVerifier.associatedTokenAddress(e.recipient, e.mint)
        val payerInputAta = PaymentVerifier.associatedTokenAddress(e.payer, s.inputMint)
        val lhCount = lighthouseTail(res, setOf(e.payer, payerUsdcAta, payerInputAta))
        val programs = d.instructions.dropLast(lhCount).map { if (it.programIdIndex >= n) fail("MALFORMED", "program from ALT") else key(it.programIdIndex) }
        programs.forEach { if (it !in ALLOWED) fail("PROGRAM_NOT_ALLOWED", it) }
        val last = programs.lastIndex

        // Final TransferChecked (same rules as the direct path).
        if (programs[last] != TOKEN) fail("UNEXPECTED_TOKEN_INSTRUCTION", "last is ${programs[last]}")
        val t = d.instructions[last]
        if (t.data.size != 10 || t.data[0].toInt() != 12) fail("UNEXPECTED_TOKEN_INSTRUCTION", "not TransferChecked")
        val acc = t.accountIndexes.map(::key)
        if (acc.size != 5) fail("REFERENCE_MISMATCH")
        if (acc[1] != e.mint) fail("MINT_MISMATCH")
        if (acc[2] != merchantAta) fail("DESTINATION_MISMATCH")
        if (acc[0] != payerUsdcAta) fail("SOURCE_MISMATCH")
        if (acc[3] != e.payer) fail("AUTHORITY_MISMATCH")
        if (le(t.data, 1, 8) != e.amountAtomic) fail("AMOUNT_MISMATCH", "${le(t.data, 1, 8)} != ${e.amountAtomic}")
        if ((t.data[9].toInt() and 0xFF) != e.decimals) fail("DECIMALS_MISMATCH")
        val ri = t.accountIndexes[4]
        if (acc[4] != e.reference || ri >= n || writable(ri) || ri < h.numRequiredSignatures) fail("REFERENCE_MISMATCH")

        // Memo (optional) right before the transfer.
        var tail = last
        val memoIdx = programs.indices.filter { programs[it] == MEMO }
        if (e.memo == null) {
            if (memoIdx.isNotEmpty()) fail("UNEXPECTED_MEMO")
        } else {
            if (memoIdx != listOf(last - 1)) fail("MEMO_MISMATCH", "position")
            val m = d.instructions[last - 1]
            if (m.accountIndexes.isNotEmpty() || !m.data.contentEquals(e.memo.encodeToByteArray())) fail("MEMO_MISMATCH")
            tail = last - 1
        }

        // Exactly one Jupiter swap, with bounded args and payer-owned endpoints.
        val jupIdx = programs.indices.filter { programs[it] == JUPITER_V6 }
        if (jupIdx.size != 1) fail("SWAP_POLICY", "jupiter ix count ${jupIdx.size}")
        val swapAt = jupIdx[0]
        val sw = d.instructions[swapAt]
        if (sw.data.size < 27 || !sw.data.copyOfRange(0, 8).contentEquals(EXACT_OUT_ROUTE)) fail("SWAP_ROUTE_NOT_ALLOWED")
        val off = sw.data.size - 19
        val out = le(sw.data, off, 8)
        val quotedIn = le(sw.data, off + 8, 8)
        val slippage = le(sw.data, off + 16, 2).toInt()
        val platformFee = sw.data[off + 18].toInt() and 0xFF
        if (out < e.amountAtomic) fail("SWAP_OUT_BELOW_AMOUNT", "$out")
        if (platformFee != 0) fail("SWAP_PLATFORM_FEE")
        val maxIn = BigInteger.valueOf(quotedIn).multiply(BigInteger.valueOf(10_000L + slippage)).add(BigInteger.valueOf(9_999)).divide(BigInteger.valueOf(10_000)).toLong()
        if (maxIn != s.maxInAtomic) fail("SWAP_MAX_IN_MISMATCH", "$maxIn != ${s.maxInAtomic}")
        val sa = sw.accountIndexes.map(::key)
        if (sa.size < 13 || sa[2] != e.payer || sa[3] != payerInputAta || sa[6] != payerUsdcAta || sa[7] != s.inputMint || sa[8] != e.mint) {
            fail("SWAP_ACCOUNTS_MISMATCH")
        }

        // Everything else: ComputeBudget, setup before the swap, cleanup / merchant ATA create after it.
        var createsMerchantAta = false
        var cuLimit: Long? = null
        var cuPrice: Long? = null
        for (i in 0 until tail) {
            if (i == swapAt) continue
            val ix = d.instructions[i]
            val a = ix.accountIndexes.map(::key)
            when (programs[i]) {
                CB -> {
                    if (ix.accountIndexes.isNotEmpty() || ix.data.isEmpty()) fail("COMPUTE_BUDGET_POLICY")
                    when {
                        ix.data[0].toInt() == 2 && ix.data.size == 5 && cuLimit == null -> cuLimit = le(ix.data, 1, 4)
                        ix.data[0].toInt() == 3 && ix.data.size == 9 && cuPrice == null -> cuPrice = le(ix.data, 1, 8)
                        else -> fail("COMPUTE_BUDGET_POLICY", "ix $i")
                    }
                }
                ATA -> {
                    if (!ix.data.contentEquals(byteArrayOf(1))) fail("SETUP_POLICY", "ATA ix $i")
                    when {
                        i < swapAt && a == listOf(e.payer, payerInputAta, e.payer, s.inputMint, SYSTEM, TOKEN) -> Unit
                        i < swapAt && a == listOf(e.payer, payerUsdcAta, e.payer, e.mint, SYSTEM, TOKEN) -> Unit
                        i > swapAt && !createsMerchantAta && a == listOf(e.payer, merchantAta, e.recipient, e.mint, SYSTEM, TOKEN) -> createsMerchantAta = true
                        else -> fail("SETUP_POLICY", "ATA accounts ix $i")
                    }
                }
                SYSTEM -> { // wrap SOL: payer -> own wSOL ATA, at most max input
                    if (s.inputMint != NATIVE_MINT || i > swapAt || ix.data.size != 12 || le(ix.data, 0, 4) != 2L) fail("SETUP_POLICY", "system ix $i")
                    if (a != listOf(e.payer, payerInputAta)) fail("SETUP_POLICY", "system accounts ix $i")
                    if (le(ix.data, 4, 8) > maxIn) fail("SETUP_POLICY", "wrap amount")
                }
                TOKEN -> {
                    val op = ix.data.firstOrNull()?.toInt()
                    when {
                        op == 17 && ix.data.size == 1 && i < swapAt && s.inputMint == NATIVE_MINT && a == listOf(payerInputAta) -> Unit // SyncNative
                        op == 9 && ix.data.size == 1 && i > swapAt && s.inputMint == NATIVE_MINT && a == listOf(payerInputAta, e.payer, e.payer) -> Unit // close wSOL -> payer
                        else -> fail("SETUP_POLICY", "token ix $i")
                    }
                }
                else -> fail("SETUP_POLICY", "${programs[i]} at $i")
            }
        }

        val price = cuPrice ?: 0L
        if (price < 0 || price > 1_000_000_000L) fail("PRIORITY_FEE_TOO_HIGH")
        val units = cuLimit ?: (200_000L * d.instructions.size)
        val priority = BigInteger.valueOf(price).multiply(BigInteger.valueOf(units)).add(BigInteger.valueOf(999_999)).divide(BigInteger.valueOf(1_000_000)).toLong()
        if (priority > PaymentVerifier.MAX_PRIORITY_FEE_LAMPORTS) fail("PRIORITY_FEE_TOO_HIGH", "$priority lamports")

        return Summary(
            b58(d.recentBlockhash), s.inputMint, quotedIn, maxIn, slippage, out, createsMerchantAta, cuLimit, cuPrice, priority,
            d.instructions.size, d.lookups.map { b58(it.tableKey) },
        )
    }

    /**
     * Wallet may only add/replace ComputeBudget instructions. Everything else (resolved accounts,
     * data, lookup tables, blockhash) must be identical to what was approved.
     */
    fun checkSignedAgainstSent(sent: ByteArray, signed: ByteArray, lookupTables: Map<String, List<String>>, b58: (ByteArray) -> String): List<String> {
        val a = resolve(sent, lookupTables, b58)
        val b = resolve(signed, lookupTables, b58)
        if (!a.d.recentBlockhash.contentEquals(b.d.recentBlockhash)) fail("SIGNED_TX_CHANGED", "blockhash")
        if (a.d.lookups.map { b58(it.tableKey) } != b.d.lookups.map { b58(it.tableKey) }) fail("SIGNED_TX_CHANGED", "lookup tables")
        // Wallet may also append trailing Lighthouse asserts (accounts re-checked by verify()).
        fun core(r: Resolved) = r.d.instructions.dropLast(lighthouseTail(r, null))
            .filter { r.keys[it.programIdIndex] != CB }
            .map { ix -> Triple(r.keys[ix.programIdIndex], ix.accountIndexes.map { r.keys[it] }, ix.data.toList()) }
        if (core(a) != core(b)) fail("SIGNED_TX_CHANGED", "instructions")
        return MessageDecoder.diff(a.d, b.d, b58)
    }

    private fun le(b: ByteArray, off: Int, len: Int): Long = (0 until len).fold(0L) { acc, k -> acc or ((b[off + k].toLong() and 0xFF) shl (8 * k)) }
}
