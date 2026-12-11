package com.android

import java.math.BigInteger
import java.security.MessageDigest

/**
 * Fail-closed policy check for a direct-USDC Solana Pay transaction (ADR-003/004/005).
 *
 * Run it twice: on the unsigned tx from the Worker (before the wallet sees it) and on the
 * tx the wallet returns (wallets such as Phantom prepend ComputeBudget instructions).
 * Anything not explicitly allowed is rejected.
 */
object PaymentVerifier {
    const val TOKEN_PROGRAM = "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"
    const val ATA_PROGRAM = "ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL"
    const val MEMO_PROGRAM = "MemoSq4gqABAXKb96qnH8TysNcWxMyWCqXgDLGmfcHr"
    const val COMPUTE_BUDGET_PROGRAM = "ComputeBudget111111111111111111111111111111"
    const val SYSTEM_PROGRAM = "11111111111111111111111111111111"

    /** Upper bound for wallet-added priority fee (lamports). Phantom observed: 75,000. */
    const val MAX_PRIORITY_FEE_LAMPORTS = 1_000_000L

    /** Wallet-only tail (ADR-005): Lighthouse guard asserts appended AFTER our last instruction. */
    const val LIGHTHOUSE = "L2TExMFKdjpN9kozasaurPirfHy9P8sbXoAN1qA3S95"
    const val MAX_LIGHTHOUSE = 4

    /** Base network fee for the single payer signature. */
    const val BASE_FEE_LAMPORTS = 5_000L

    open class VerificationException(val code: String, detail: String? = null) :
        IllegalStateException(if (detail == null) code else "$code: $detail")

    /** Wallet-signed message has a priority fee different from the reviewed one: signed bytes are discarded, nothing is sent, a new review is required. */
    class FeeChangedException(val reviewedLamports: Long, val observedLamports: Long) :
        VerificationException("FEE_CHANGED", "reviewed $reviewedLamports != signed $observedLamports lamports")

    /**
     * Number of trailing Lighthouse instructions (0 if none), static keys only. Throws if Lighthouse appears anywhere else,
     * more than [MAX_LIGHTHOUSE] trail, or (when [payerAccounts] != null) an assert touches an account that is not the payer's.
     */
    internal fun lighthouseTail(d: MessageDecoder.Decoded, keys: List<String>, payerAccounts: Set<String>?): Int {
        val ixs = d.instructions
        val isLh = ixs.map { keys.getOrNull(it.programIdIndex) == LIGHTHOUSE }
        var k = 0
        while (k < ixs.size && isLh[ixs.size - 1 - k]) k++
        if (isLh.subList(0, ixs.size - k).any { it }) fail("LIGHTHOUSE_POLICY", "not trailing")
        if (k > MAX_LIGHTHOUSE) fail("LIGHTHOUSE_POLICY", "count $k")
        if (payerAccounts != null) for (ix in ixs.takeLast(k)) {
            val a = ix.accountIndexes.map { keys.getOrNull(it) ?: fail("MALFORMED", "account index $it") }
            if (a.isEmpty() || a.any { it !in payerAccounts }) fail("LIGHTHOUSE_POLICY", "accounts")
        }
        return k
    }

    data class Expected(
        val payer: String,
        val recipient: String,
        val mint: String,
        val decimals: Int,
        val amountAtomic: Long,
        val reference: String,
        val memo: String?,
    )

    data class Summary(
        val blockhash: String,
        val createsMerchantAta: Boolean,
        val computeUnitLimit: Long?,
        val computeUnitPriceMicroLamports: Long?,
        val priorityFeeLamports: Long,
        val instructionCount: Int,
    )

    private fun fail(code: String, detail: String? = null): Nothing = throw VerificationException(code, detail)

    fun verify(message: ByteArray, e: Expected, b58: (ByteArray) -> String): Summary {
        val d = try { MessageDecoder.decode(message) } catch (x: IllegalArgumentException) { fail("MALFORMED", x.message) }
        val keys = d.staticKeys.map(b58)
        val h = d.header
        val n = keys.size

        // Structure: single signer = payer, no lookup tables on the direct path (ADR-004).
        if (d.lookups.isNotEmpty()) fail("LOOKUP_TABLE_NOT_ALLOWED")
        if (h.numRequiredSignatures != 1 || h.numReadonlySigned != 0) fail("SIGNER_POLICY", "${h.numRequiredSignatures}/${h.numReadonlySigned}")
        if (keys[0] != e.payer) fail("PAYER_MISMATCH")
        if (keys.toSet().size != n) fail("MALFORMED", "duplicate keys")
        fun writable(i: Int) = if (i < h.numRequiredSignatures) i < h.numRequiredSignatures - h.numReadonlySigned else i < n - h.numReadonlyUnsigned
        fun key(i: Int) = keys.getOrNull(i) ?: fail("MALFORMED", "account index $i")

        // Wallet-only trailing Lighthouse asserts on the payer's own accounts are ignored by the policy below.
        val payerAta = associatedTokenAddress(e.payer, e.mint)
        val ixs = d.instructions.dropLast(lighthouseTail(d, keys, setOf(e.payer, payerAta)))

        // Classify instructions; only four programs are acceptable.
        val programs = ixs.map { key(it.programIdIndex) }
        programs.forEach { if (it !in setOf(TOKEN_PROGRAM, ATA_PROGRAM, MEMO_PROGRAM, COMPUTE_BUDGET_PROGRAM)) fail("PROGRAM_NOT_ALLOWED", it) }
        val tokenIdx = programs.indices.filter { programs[it] == TOKEN_PROGRAM }
        if (tokenIdx.size != 1 || tokenIdx[0] != ixs.lastIndex) fail("UNEXPECTED_TOKEN_INSTRUCTION", "token ix at $tokenIdx")

        // Final TransferChecked: payer ATA -> merchant ATA, exact amount, reference read-only.
        val merchantAta = associatedTokenAddress(e.recipient, e.mint)
        val t = ixs.last()
        if (t.data.size != 10 || t.data[0].toInt() != 12) fail("UNEXPECTED_TOKEN_INSTRUCTION", "not TransferChecked")
        val acc = t.accountIndexes.map(::key)
        if (acc.size < 4) fail("MALFORMED", "TransferChecked accounts")
        if (acc[1] != e.mint) fail("MINT_MISMATCH")
        if (acc[2] != merchantAta) fail("DESTINATION_MISMATCH")
        if (acc[0] != payerAta) fail("SOURCE_MISMATCH")
        if (acc[3] != e.payer) fail("AUTHORITY_MISMATCH")
        val amount = (0 until 8).fold(0L) { a, k -> a or ((t.data[1 + k].toLong() and 0xFF) shl (8 * k)) }
        if (amount != e.amountAtomic) fail("AMOUNT_MISMATCH", "$amount != ${e.amountAtomic}")
        if ((t.data[9].toInt() and 0xFF) != e.decimals) fail("DECIMALS_MISMATCH")
        val refIdx = t.accountIndexes.drop(4)
        if (refIdx.size != 1 || key(refIdx[0]) != e.reference || writable(refIdx[0]) || refIdx[0] < h.numRequiredSignatures) {
            fail("REFERENCE_MISMATCH")
        }

        // Memo (optional): exactly what the QR said, right before the transfer, no signers.
        val memoIdx = programs.indices.filter { programs[it] == MEMO_PROGRAM }
        if (e.memo == null) {
            if (memoIdx.isNotEmpty()) fail("UNEXPECTED_MEMO")
        } else {
            if (memoIdx != listOf(ixs.lastIndex - 1)) fail("MEMO_MISMATCH", "position")
            val m = ixs[memoIdx[0]]
            if (m.accountIndexes.isNotEmpty() || !m.data.contentEquals(e.memo.encodeToByteArray())) fail("MEMO_MISMATCH")
        }

        // Optional idempotent create of the merchant ATA, funded by payer.
        val ataIdx = programs.indices.filter { programs[it] == ATA_PROGRAM }
        if (ataIdx.size > 1) fail("ATA_CREATE_MISMATCH", "multiple")
        ataIdx.firstOrNull()?.let { i ->
            val ix = ixs[i]
            val a = ix.accountIndexes.map(::key)
            if (!ix.data.contentEquals(byteArrayOf(1)) || a != listOf(e.payer, merchantAta, e.recipient, e.mint, SYSTEM_PROGRAM, TOKEN_PROGRAM)) {
                fail("ATA_CREATE_MISMATCH")
            }
        }

        // ComputeBudget: only limit/price, at most one each, bounded priority fee.
        var cuLimit: Long? = null
        var cuPrice: Long? = null
        programs.indices.filter { programs[it] == COMPUTE_BUDGET_PROGRAM }.forEach { i ->
            val ix = ixs[i]
            if (ix.accountIndexes.isNotEmpty() || ix.data.isEmpty()) fail("COMPUTE_BUDGET_POLICY")
            fun le(off: Int, len: Int) = (0 until len).fold(0L) { a, k -> a or ((ix.data[off + k].toLong() and 0xFF) shl (8 * k)) }
            when {
                ix.data[0].toInt() == 2 && ix.data.size == 5 && cuLimit == null -> cuLimit = le(1, 4)
                ix.data[0].toInt() == 3 && ix.data.size == 9 && cuPrice == null -> cuPrice = le(1, 8)
                else -> fail("COMPUTE_BUDGET_POLICY", "ix $i")
            }
        }
        val price = cuPrice ?: 0L
        if (price < 0 || price > 1_000_000_000L) fail("PRIORITY_FEE_TOO_HIGH")
        val units = cuLimit ?: (200_000L * d.instructions.size)
        val priority = BigInteger.valueOf(price).multiply(BigInteger.valueOf(units)).add(BigInteger.valueOf(999_999)).divide(BigInteger.valueOf(1_000_000)).toLong()
        if (priority > MAX_PRIORITY_FEE_LAMPORTS) fail("PRIORITY_FEE_TOO_HIGH", "$priority lamports")

        // Writable accounts limited to what this payment must touch.
        val allowedWritable = setOf(e.payer, payerAta, merchantAta)
        keys.indices.filter(::writable).forEach { if (keys[it] !in allowedWritable) fail("WRITABLE_NOT_ALLOWED", keys[it]) }

        return Summary(b58(d.recentBlockhash), ataIdx.isNotEmpty(), cuLimit, cuPrice, priority, d.instructions.size)
    }

    /**
     * Wallet may only add/replace ComputeBudget instructions and append <= [MAX_LIGHTHOUSE] trailing Lighthouse asserts
     * (their accounts are re-checked by [verify]); everything else must be identical to what was approved
     * (same blockhash, same non-ComputeBudget instructions).
     */
    fun checkSignedAgainstSent(sent: ByteArray, signed: ByteArray, b58: (ByteArray) -> String): List<String> {
        val a = MessageDecoder.decode(sent)
        val b = MessageDecoder.decode(signed)
        if (!a.recentBlockhash.contentEquals(b.recentBlockhash)) fail("SIGNED_TX_CHANGED", "blockhash")
        fun core(d: MessageDecoder.Decoded) = d.instructions
            .dropLast(lighthouseTail(d, d.staticKeys.map(b58), null))
            .filter { b58(d.staticKeys[it.programIdIndex]) != COMPUTE_BUDGET_PROGRAM }
            .map { ix -> Triple(b58(d.staticKeys[ix.programIdIndex]), ix.accountIndexes.map { b58(d.staticKeys[it]) }, ix.data.toList()) }
        if (core(a) != core(b)) fail("SIGNED_TX_CHANGED", "instructions")
        return MessageDecoder.diff(a, b, b58)
    }

    // --- Associated token address (PDA) -----------------------------------------------

    fun associatedTokenAddress(owner: String, mint: String): String {
        val b58 = { s: String -> SolanaPay.base58Decode(s) ?: fail("MALFORMED", "base58") }
        return base58Encode(findProgramAddress(listOf(b58(owner), b58(TOKEN_PROGRAM), b58(mint)), b58(ATA_PROGRAM)))
    }

    /** PDA (first valid bump) for [seeds] under [program]. */
    internal fun programAddress(seeds: List<ByteArray>, program: ByteArray): ByteArray = findProgramAddress(seeds, program)

    private fun findProgramAddress(seeds: List<ByteArray>, program: ByteArray): ByteArray {
        for (bump in 255 downTo 0) {
            val md = MessageDigest.getInstance("SHA-256")
            seeds.forEach(md::update)
            md.update(byteArrayOf(bump.toByte()))
            md.update(program)
            md.update("ProgramDerivedAddress".encodeToByteArray())
            val h = md.digest()
            if (!isOnCurve(h)) return h
        }
        fail("MALFORMED", "no PDA")
    }

    private val P = BigInteger.TWO.pow(255).subtract(BigInteger.valueOf(19))
    private val D = BigInteger.valueOf(-121665).multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
    private val SQRT_M1 = BigInteger.TWO.modPow(P.subtract(BigInteger.ONE).divide(BigInteger.valueOf(4)), P)

    /** RFC 8032 point decompression check (same rule as solana `is_on_curve`). */
    internal fun isOnCurve(enc: ByteArray): Boolean {
        val le = enc.reversedArray()
        val sign = (le[0].toInt() and 0x80) != 0
        le[0] = (le[0].toInt() and 0x7F).toByte()
        val y = BigInteger(1, le)
        if (y >= P) return false
        val y2 = y.multiply(y).mod(P)
        val u = y2.subtract(BigInteger.ONE).mod(P)
        val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
        val x2 = u.multiply(v.modInverse(P)).mod(P)
        var x = x2.modPow(P.add(BigInteger.valueOf(3)).divide(BigInteger.valueOf(8)), P)
        if (x.multiply(x).mod(P) != x2) {
            x = x.multiply(SQRT_M1).mod(P)
            if (x.multiply(x).mod(P) != x2) return false
        }
        return !(x.signum() == 0 && sign)
    }

    private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

    fun base58Encode(b: ByteArray): String {
        var n = BigInteger(1, b)
        val sb = StringBuilder()
        val base = BigInteger.valueOf(58)
        while (n.signum() > 0) {
            val (q, r) = n.divideAndRemainder(base)
            sb.append(ALPHABET[r.toInt()])
            n = q
        }
        b.takeWhile { it == 0.toByte() }.forEach { _ -> sb.append('1') }
        return sb.reverse().toString()
    }
}
