package com.android

import java.math.BigInteger
import java.net.URLEncoder
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Strict Solana Pay transfer-request parser/encoder (POC policy, fail closed).
 * Mirrors worker/src/solanaPay.ts; both are tested against fixtures/solana-pay/cases.json.
 */
object SolanaPay {
    enum class Network { DEVNET, MAINNET }

    data class Usdc(val mint: String, val decimals: Int)

    val USDC = mapOf(
        Network.DEVNET to Usdc("4zMMC9srt5Ri5X14GAgXhaHii3GnPAEERYPJgZJDncDU", 6),
        Network.MAINNET to Usdc("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v", 6),
    )

    data class TransferRequest(
        val recipient: String,
        val mint: String,
        val amountAtomic: Long, // u64 values fit unsigned; POC rejects > Long.MAX via BAD_AMOUNT
        val reference: String,
        val label: String?,
        val message: String?,
        val memo: String?,
    )

    class SolanaPayException(val code: String, detail: String? = null) :
        IllegalArgumentException(if (detail == null) code else "$code: $detail")

    private const val B58 = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private val KNOWN = setOf("amount", "spl-token", "reference", "label", "message", "memo")
    private val AMOUNT_RE = Regex("^(0|[1-9][0-9]*)(\\.[0-9]+)?$")

    fun base58Decode(s: String): ByteArray? {
        if (s.isEmpty()) return null
        var n = BigInteger.ZERO
        for (c in s) {
            val v = B58.indexOf(c)
            if (v < 0) return null
            n = n.multiply(BigInteger.valueOf(58)).add(BigInteger.valueOf(v.toLong()))
        }
        var bytes = if (n.signum() == 0) ByteArray(0) else n.toByteArray().let { if (it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
        val leading = s.takeWhile { it == '1' }.length
        if (leading > 0) bytes = ByteArray(leading) + bytes
        return bytes
    }

    fun isPubkey(s: String) = base58Decode(s)?.size == 32

    fun parseAmount(s: String, decimals: Int): Long {
        if (!AMOUNT_RE.matches(s)) throw SolanaPayException("BAD_AMOUNT", s)
        val parts = s.split('.')
        val frac = parts.getOrElse(1) { "" }
        if (frac.length > decimals) throw SolanaPayException("BAD_AMOUNT", "too many decimals")
        val atomic = BigInteger(parts[0]).multiply(BigInteger.TEN.pow(decimals)).add(BigInteger(frac.padEnd(decimals, '0').ifEmpty { "0" }))
        if (atomic.signum() == 0 || atomic > BigInteger.valueOf(Long.MAX_VALUE)) throw SolanaPayException("BAD_AMOUNT", "out of range")
        return atomic.toLong()
    }

    fun formatAmount(atomic: Long, decimals: Int): String {
        if (atomic <= 0) throw SolanaPayException("BAD_AMOUNT", "out of range")
        val base = BigInteger.TEN.pow(decimals)
        val (q, r) = BigInteger.valueOf(atomic).divideAndRemainder(base)
        val frac = r.toString().padStart(decimals, '0').trimEnd('0')
        return if (frac.isEmpty()) q.toString() else "$q.$frac"
    }

    private fun decode(v: String): String {
        // Strict: reject malformed escapes AND invalid UTF-8 (URLDecoder alone replaces them).
        if (Regex("%(?![0-9A-Fa-f]{2})").containsMatchIn(v)) throw SolanaPayException("BAD_ENCODING")
        val bytes = java.io.ByteArrayOutputStream()
        var i = 0
        val src = v.replace('+', ' ')
        while (i < src.length) {
            val c = src[i]
            if (c == '%') { bytes.write(src.substring(i + 1, i + 3).toInt(16)); i += 3 } else { bytes.write(c.toString().toByteArray(StandardCharsets.UTF_8)); i++ }
        }
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes.toByteArray())).toString()
        } catch (e: CharacterCodingException) {
            throw SolanaPayException("BAD_ENCODING")
        }
    }

    fun parse(url: String, network: Network): TransferRequest {
        if (!url.startsWith("solana:")) throw SolanaPayException("NOT_SOLANA_URL")
        val rest = url.removePrefix("solana:")
        val q = rest.indexOf('?')
        val path = if (q < 0) rest else rest.substring(0, q)
        val query = if (q < 0) "" else rest.substring(q + 1)
        val decodedPath = decode(path)
        if (Regex("^https?:", RegexOption.IGNORE_CASE).containsMatchIn(path) || Regex("^https?:", RegexOption.IGNORE_CASE).containsMatchIn(decodedPath)) {
            throw SolanaPayException("TRANSACTION_REQUEST_UNSUPPORTED")
        }
        if (!isPubkey(decodedPath)) throw SolanaPayException("BAD_RECIPIENT")

        val params = linkedMapOf<String, MutableList<String>>()
        if (query.isNotEmpty()) for (part in query.split('&')) {
            val eq = part.indexOf('=')
            val key = decode(if (eq < 0) part else part.substring(0, eq))
            val value = decode(if (eq < 0) "" else part.substring(eq + 1))
            if (key !in KNOWN) throw SolanaPayException("UNKNOWN_PARAM", key)
            params.getOrPut(key) { mutableListOf() }.add(value)
        }
        params.forEach { (k, v) -> if (k != "reference" && v.size > 1) throw SolanaPayException("DUPLICATE_PARAM", k) }
        fun one(k: String) = params[k]?.firstOrNull()

        val amount = one("amount") ?: throw SolanaPayException("MISSING_AMOUNT")
        val mint = one("spl-token") ?: throw SolanaPayException("MISSING_SPL_TOKEN")
        val usdc = USDC.getValue(network)
        if (mint != usdc.mint) throw SolanaPayException("MINT_NOT_ALLOWED", mint)
        val amountAtomic = parseAmount(amount, usdc.decimals)
        val refs = params["reference"].orEmpty()
        if (refs.isEmpty()) throw SolanaPayException("MISSING_REFERENCE")
        if (refs.size > 1) throw SolanaPayException("MULTIPLE_REFERENCES")
        if (!isPubkey(refs[0])) throw SolanaPayException("BAD_REFERENCE")
        return TransferRequest(decodedPath, mint, amountAtomic, refs[0], one("label"), one("message"), one("memo"))
    }

    private fun enc(s: String) = URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20")

    fun encode(r: TransferRequest, network: Network): String {
        val usdc = USDC.getValue(network)
        if (r.mint != usdc.mint) throw SolanaPayException("MINT_NOT_ALLOWED", r.mint)
        if (!isPubkey(r.recipient)) throw SolanaPayException("BAD_RECIPIENT")
        if (!isPubkey(r.reference)) throw SolanaPayException("BAD_REFERENCE")
        val parts = mutableListOf(
            "amount=${formatAmount(r.amountAtomic, usdc.decimals)}",
            "spl-token=${r.mint}",
            "reference=${r.reference}",
        )
        r.label?.let { parts += "label=${enc(it)}" }
        r.message?.let { parts += "message=${enc(it)}" }
        r.memo?.let { parts += "memo=${enc(it)}" }
        return "solana:${r.recipient}?${parts.joinToString("&")}"
    }
}
