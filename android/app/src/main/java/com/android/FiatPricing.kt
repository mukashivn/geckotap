package com.android

import org.json.JSONObject
import java.math.BigInteger
import java.time.Instant

/**
 * Feature 002: merchant prices in local fiat; the invoice is fixed in USDC at creation.
 * Integer math only (BigInteger). Same rounding as worker/src/fiat.ts (half-up to 1 USDC atomic unit) and same test vectors.
 */
object FiatPricing {
    /** Currency of an amount. [USDC] = no conversion; Settings offers [FIATS] only. */
    enum class Currency(val decimals: Int, val label: String) {
        USDC(6, "USDC (no conversion)"),
        VND(0, "Vietnamese dong"), USD(2, "US dollar"), EUR(2, "Euro"), SGD(2, "Singapore dollar"), THB(2, "Thai baht"),
        IDR(0, "Indonesian rupiah"), PHP(2, "Philippine peso"), JPY(0, "Japanese yen"), KRW(0, "South Korean won"), INR(2, "Indian rupee");

        val isFiat get() = this != USDC

        companion object {
            fun fromCode(code: String?): Currency = entries.firstOrNull { it.name == code } ?: USDC

            /** Settings choices: fiat only (USDC vs fiat entry is a switch on Receive). */
            val FIATS get() = entries.filter { it.isFiat }

            private val EUROZONE = setOf("AT", "BE", "HR", "CY", "EE", "FI", "FR", "DE", "GR", "IE", "IT", "LV", "LT", "LU", "MT", "NL", "PT", "SK", "SI", "ES")

            /** First-run fiat from the device region (ISO 3166 code); unsupported regions get USD. */
            fun defaultFor(region: String?): Currency = when (val r = region?.uppercase()) {
                "VN" -> VND; "SG" -> SGD; "TH" -> THB; "ID" -> IDR; "PH" -> PHP; "JP" -> JPY; "KR" -> KRW; "IN" -> INR
                in EUROZONE -> EUR
                else -> USD
            }
        }
    }

    /** Rates older than this cannot price a new invoice (FR-005); the Worker enforces the same bound. */
    const val MAX_RATE_AGE_MS = 5 * 60_000L

    /** Max whole digits typed on the keypad for fiat (12 digits fits the 1,000,000 USDC sanity bound in VND/IDR). */
    const val MAX_FIAT_WHOLE_DIGITS = 12

    private val RATE_RE = Regex("^([0-9]+)(?:\\.([0-9]+))?(?:[eE]([-+]?[0-9]+))?$")
    private val INPUT_RE = Regex("^(0|[1-9][0-9]*)(\\.[0-9]+)?$")

    /** Exact rational `num / 10^scale`, or null when not a positive decimal. */
    fun parseDecimal(s: String): Pair<BigInteger, Int>? {
        val m = RATE_RE.matchEntire(s.trim()) ?: return null
        val frac = m.groupValues[2]
        var scale = frac.length - (m.groupValues[3].ifEmpty { "0" }.toIntOrNull() ?: return null)
        var num = BigInteger(m.groupValues[1] + frac)
        if (scale < 0) { num = num.multiply(BigInteger.TEN.pow(-scale)); scale = 0 }
        if (num.signum() <= 0 || scale > 40) return null
        return num to scale
    }

    /** round_half_up(minor * 10^6 * 10^scale / (10^decimals * num)). Null on a bad rate. */
    fun toAtomic(amountMinor: Long, decimals: Int, rate: String): Long? {
        val (rn, scale) = parseDecimal(rate) ?: return null
        val num = BigInteger.valueOf(amountMinor).multiply(BigInteger.TEN.pow(6 + scale))
        val den = BigInteger.TEN.pow(decimals).multiply(rn)
        val q = num.shiftLeft(1).add(den).divide(den.shiftLeft(1))
        return if (q.bitLength() < 63) q.toLong() else null
    }

    /** USDC atomic -> fiat minor: round_half_up(atomic * 10^decimals * num / (10^6 * 10^scale)). Same as the Worker. */
    fun toMinor(amountAtomic: Long, decimals: Int, rate: String): Long? {
        val (rn, scale) = parseDecimal(rate) ?: return null
        val num = BigInteger.valueOf(amountAtomic).multiply(BigInteger.TEN.pow(decimals)).multiply(rn)
        val den = BigInteger.TEN.pow(6 + scale)
        val q = num.shiftLeft(1).add(den).divide(den.shiftLeft(1))
        return if (q.bitLength() < 63) q.toLong() else null
    }

    /** Fiat record for a USDC amount at [q] (kind [kind]); null when it rounds to 0. */
    fun referenceOf(amountAtomic: Long, q: Quote, kind: String): JournalFiat? =
        toMinor(amountAtomic, q.currency.decimals, q.rate)?.takeIf { it > 0 }?.let { JournalFiat(q.currency.name, it, q.rate, q.observedAtMs, kind) }

    /** Typed fiat text to minor units. Null when empty/malformed/too many decimals/zero. */
    fun parseMinor(text: String, c: Currency): Long? {
        val s = text.trim()
        if (!INPUT_RE.matches(s)) return null
        val whole = s.substringBefore('.')
        val frac = s.substringAfter('.', "")
        if (frac.length > c.decimals || whole.length > MAX_FIAT_WHOLE_DIGITS) return null
        val minor = BigInteger(whole).multiply(BigInteger.TEN.pow(c.decimals)).add(if (frac.isEmpty()) BigInteger.ZERO else BigInteger(frac.padEnd(c.decimals, '0')))
        return minor.toLong().takeIf { it > 0 }
    }

    /** Locale-independent grouping: `55,000` / `19.99` / `1,234.50`. */
    fun format(amountMinor: Long, c: Currency): String {
        val s = amountMinor.toString().padStart(c.decimals + 1, '0')
        val whole = if (c.decimals == 0) s else s.dropLast(c.decimals)
        val grouped = whole.reversed().chunked(3).joinToString(",").reversed()
        return if (c.decimals == 0) grouped else "$grouped.${s.takeLast(c.decimals)}"
    }

    fun formatWithCode(amountMinor: Long, c: Currency) = "${format(amountMinor, c)} ${c.name}"

    /** Rate for display: at most 2 decimals for large rates, 4 significant decimals for small ones (no float). */
    fun formatRate(rate: String): String {
        val (n, scale) = parseDecimal(rate) ?: return rate
        val keep = if (n.toString().length - scale >= 3) 2 else 4
        val scaled = if (scale > keep) n.add(BigInteger.TEN.pow(scale - keep).shiftRight(1)).divide(BigInteger.TEN.pow(scale - keep)) else n.multiply(BigInteger.TEN.pow(keep - scale))
        val s = scaled.toString().padStart(keep + 1, '0')
        val whole = s.dropLast(keep).reversed().chunked(3).joinToString(",").reversed()
        val frac = s.takeLast(keep).trimEnd('0')
        return if (frac.isEmpty()) whole else "$whole.$frac"
    }

    /** Typed key on the fiat keypad. 0-decimal currencies ignore ".". */
    fun press(current: String, key: String, c: Currency): String = when {
        key == "000" -> (1..3).fold(current) { acc, _ -> press(acc, "0", c) }
        key == AmountKeypad.BACKSPACE -> current.dropLast(1)
        key == "." -> if (c.decimals == 0 || '.' in current) current else if (current.isEmpty()) "0." else "$current."
        key.length == 1 && key[0].isDigit() -> {
            val frac = current.substringAfter('.', "")
            when {
                current == "0" -> key
                '.' in current -> if (frac.length >= c.decimals) current else current + key
                current.length >= MAX_FIAT_WHOLE_DIGITS -> current
                else -> current + key
            }
        }
        else -> current
    }

    /** Live keypad display with grouping, keeping a trailing "." or typed decimals. */
    fun displayInput(current: String): String {
        if (current.isEmpty()) return "0"
        val whole = current.substringBefore('.')
        val grouped = whole.reversed().chunked(3).joinToString(",").reversed()
        return if ('.' in current) "$grouped.${current.substringAfter('.')}" else grouped
    }

    /** CoinGecko USDC price in a fiat currency, as served by the Worker (`GET /v1/fiat/rate`). */
    data class Quote(val currency: Currency, val rate: String, val observedAtMs: Long, val stale: Boolean) {
        fun ageMs(nowMs: Long) = (nowMs - observedAtMs).coerceAtLeast(0)
        fun usable(nowMs: Long) = ageMs(nowMs) <= MAX_RATE_AGE_MS
    }

    fun parseQuote(o: JSONObject, expected: Currency): Quote {
        val c = Currency.fromCode(o.getString("currency"))
        check(c == expected && c.isFiat && o.getInt("decimals") == c.decimals) { "Worker returned a different currency" }
        val rate = o.getString("rate")
        checkNotNull(parseDecimal(rate)) { "bad rate" }
        return Quote(c, rate, Instant.parse(o.getString("observedAt")).toEpochMilli(), o.optBoolean("stale", false))
    }

    /** Invoice view `fiat` object to journal record. Null for plain USDC invoices or anything malformed (never guessed). */
    fun fromInvoiceView(view: JSONObject): JournalFiat? {
        val f = view.optJSONObject("fiat") ?: return null
        return runCatching {
            val c = Currency.fromCode(f.getString("currency"))
            check(c.isFiat && f.getInt("decimals") == c.decimals)
            val rate = f.getString("rate").also { checkNotNull(parseDecimal(it)) }
            JournalFiat(c.name, f.getString("amountMinor").toLong().also { check(it > 0) }, rate, Instant.parse(f.getString("observedAt")).toEpochMilli(),
                if (f.optString("kind") == JournalFiat.REFERENCE) JournalFiat.REFERENCE else JournalFiat.PRICE)
        }.getOrNull()
    }

    fun ageText(ageMs: Long): String {
        val s = ageMs / 1000
        return if (s < 60) "${s}s ago" else "${s / 60} min ago"
    }

    /** "55,000 VND" for a merchant price; "≈ 52,163 VND" for a reference/payer value (null-safe for unknown codes). */
    fun priceText(f: JournalFiat): String {
        val c = Currency.fromCode(f.currency)
        val v = if (c.isFiat) formatWithCode(f.amountMinor, c) else f.currency
        return if (f.isPrice) v else "≈ $v"
    }

    /** "1 USDC = 26,081.68 VND · CoinGecko, 08:53 UTC" */
    fun rateText(f: JournalFiat): String {
        val t = java.time.format.DateTimeFormatter.ofPattern("HH:mm 'UTC'").withZone(java.time.ZoneOffset.UTC).format(Instant.ofEpochMilli(f.observedAtMs))
        return "1 USDC = ${formatRate(f.rate)} ${f.currency} · Price data by CoinGecko, $t"
    }
}
