package com.android

import org.json.JSONObject
import java.time.Instant

/** Pure merchant-side rules for creating an invoice (no Android types; unit tested). */
object ReceiveModel {
    const val MIN_ATOMIC = 10_000L // 0.01 USDC
    /** No business maximum (owner decision 2026-12-13): 1,000,000 USDC is only a sanity bound against absurd input. */
    const val MAX_ATOMIC = 1_000_000_000_000L
    const val DECIMALS = 6

    private val AMOUNT_RE = Regex("^(0|[1-9][0-9]*)(\\.[0-9]+)?$")

    sealed interface Amount {
        data class Valid(val atomic: Long) : Amount
        data class Invalid(val reason: Reason) : Amount
        enum class Reason { EMPTY, MALFORMED, TOO_MANY_DECIMALS, TOO_LOW, TOO_HIGH }
    }

    /** Exact decimal entry to atomic USDC. No rounding: more than 6 decimals is rejected, never truncated. */
    fun parseAmountInput(text: String): Amount {
        val s = text.trim()
        if (s.isEmpty()) return Amount.Invalid(Amount.Reason.EMPTY)
        if (!AMOUNT_RE.matches(s)) return Amount.Invalid(Amount.Reason.MALFORMED)
        val frac = s.substringAfter('.', "")
        if (frac.length > DECIMALS) return Amount.Invalid(Amount.Reason.TOO_MANY_DECIMALS)
        // Integer part is bounded before arithmetic so huge input cannot overflow.
        val whole = s.substringBefore('.')
        if (whole.length > 7) return Amount.Invalid(Amount.Reason.TOO_HIGH)
        val atomic = whole.toLong() * 1_000_000L + frac.padEnd(DECIMALS, '0').ifEmpty { "0" }.toLong()
        return when {
            atomic < MIN_ATOMIC -> Amount.Invalid(Amount.Reason.TOO_LOW)
            atomic > MAX_ATOMIC -> Amount.Invalid(Amount.Reason.TOO_HIGH)
            else -> Amount.Valid(atomic)
        }
    }

    /** Full precision, trailing zeros trimmed only (`0.010001` is never shown as `0.01`). */
    fun display(atomic: Long): String = SolanaPay.formatAmount(atomic, DECIMALS)

    sealed interface Recipient {
        data class Ok(val address: String, val isAlternate: Boolean) : Recipient
        data class NeedsConfirmation(val address: String) : Recipient
        data object Invalid : Recipient
        data object NoWallet : Recipient
    }

    /** Default = connected wallet. A different address is used only after explicit confirmation. */
    fun resolveRecipient(connectedWallet: String?, alternateInput: String?, alternateConfirmed: Boolean): Recipient {
        if (connectedWallet == null) return Recipient.NoWallet
        val alt = alternateInput?.trim().orEmpty()
        if (alt.isEmpty() || alt == connectedWallet) return Recipient.Ok(connectedWallet, false)
        if (!SolanaPay.isPubkey(alt)) return Recipient.Invalid
        return if (alternateConfirmed) Recipient.Ok(alt, true) else Recipient.NeedsConfirmation(alt)
    }

    fun expirySeconds(prefs: JournalPreferences): Int = prefs.defaultExpirySeconds

    fun createRequest(network: Network, recipient: String, atomic: Long, label: String?, memo: String?, expirySeconds: Int, fiat: Pair<FiatPricing.Currency, Long>? = null, reference: FiatPricing.Currency? = null): JSONObject {
        val o = JSONObject()
            .put("network", if (network == Network.MAINNET) "mainnet" else "devnet")
            .put("recipient", recipient)
            .put("amountAtomic", atomic.toString())
            .put("expirySeconds", expirySeconds)
        fiat?.let { (c, minor) -> o.put("fiat", JSONObject().put("currency", c.name).put("amountMinor", minor.toString())) }
        if (fiat == null) reference?.takeIf { it.isFiat }?.let { o.put("fiatReference", JSONObject().put("currency", it.name)) }
        label?.trim()?.takeIf { it.isNotEmpty() }?.let { o.put("label", it) }
        memo?.trim()?.takeIf { it.isNotEmpty() }?.let { o.put("memo", it) }
        return o
    }

    fun statusOf(verifyResponse: JSONObject): InvoiceStatus? =
        InvoiceStatus.entries.firstOrNull { it.name == verifyResponse.optString("status") }

    /** Polling stops here: FINALIZED = done; EXPIRED = deadline passed with nothing credited. CONFIRMED keeps polling until FINALIZED. */
    fun isTerminal(s: InvoiceStatus) = s == InvoiceStatus.FINALIZED || s == InvoiceStatus.EXPIRED

    /** A payment sent just before the deadline may land after it: keep verifying this long past expiry. */
    const val POLL_GRACE_MS = 60_000L

    fun shouldPoll(status: InvoiceStatus, expiresAtMs: Long, nowMs: Long): Boolean = when (status) {
        InvoiceStatus.FINALIZED -> false
        InvoiceStatus.PENDING, InvoiceStatus.CONFIRMED -> true
        InvoiceStatus.OPEN, InvoiceStatus.EXPIRED -> nowMs <= expiresAtMs + POLL_GRACE_MS
    }

    /** True when a finalized receipt with a known signature lacks chain fee enrichment (eligible for one-shot read-only refresh). */
    fun needsEnrichment(receipt: JournalReceipt?): Boolean =
        receipt != null && receipt.commitment == Commitment.FINALIZED && receipt.signature.isNotBlank() && receipt.chainFeeLamports == null

    /** Receipts reported by the Worker verifier; actuals stay null when unknown (never invented). */
    fun toJournalReceipts(verifyResponse: JSONObject, invoice: JournalInvoice): List<JournalReceipt> {
        val arr = verifyResponse.optJSONArray("receipts") ?: return emptyList()
        fun JSONObject.optNonNullString(k: String): String? = if (!has(k) || isNull(k)) null else getString(k)
        return (0 until arr.length()).map { i ->
            val r = arr.getJSONObject(i)
            JournalReceipt(
                network = invoice.network, signature = r.getString("signature"), invoiceId = invoice.id, wallet = invoice.wallet,
                slot = if (r.isNull("slot")) null else r.getLong("slot"),
                merchantCreditAtomic = r.getString("amountAtomic").toLong(),
                commitment = if (r.getString("commitment") == "finalized") Commitment.FINALIZED else Commitment.CONFIRMED,
                payer = r.optNonNullString("payer"),
                debitAtomic = r.optNonNullString("debitAtomic")?.toLongOrNull(),
                debitMint = r.optNonNullString("debitMint"),
                chainFeeLamports = if (!r.has("chainFeeLamports") || r.isNull("chainFeeLamports")) null else r.getLong("chainFeeLamports"),
                duplicate = r.getBoolean("duplicate"), late = r.getBoolean("late"),
                verifiedAtMs = Instant.parse(r.getString("verifiedAt")).toEpochMilli(),
                timingUnknown = r.optBoolean("timingUnknown", false),
            )
        }
    }

    /** Worker invoice view to local journal record (this device is the merchant). */
    fun toJournalInvoice(view: JSONObject, wallet: String): JournalInvoice = JournalInvoice(
        id = view.getString("id"),
        wallet = wallet,
        network = if (view.getString("network") == "mainnet") Network.MAINNET else Network.DEVNET,
        direction = Direction.RECEIVED,
        recipient = view.getString("recipient"),
        mint = view.getString("mint"),
        amountAtomic = view.getString("amountAtomic").toLong(),
        reference = view.getString("reference"),
        label = if (view.isNull("label")) null else view.getString("label"),
        memo = if (view.isNull("memo")) null else view.getString("memo"),
        createdAtMs = Instant.parse(view.getString("createdAt")).toEpochMilli(),
        expiresAtMs = Instant.parse(view.getString("expiresAt")).toEpochMilli(),
        status = InvoiceStatus.valueOf(view.getString("status")),
        fiat = FiatPricing.fromInvoiceView(view),
    )

    /** Highest amount a new invoice may request on [network]: the sanity bound only (no per-network cap). */
    @Suppress("UNUSED_PARAMETER")
    fun maxAtomic(network: Network): Long = MAX_ATOMIC

    /** Fiat entry result: the USDC amount to request (half-up from the quote) or why not. */
    sealed interface FiatAmount {
        data class Valid(val amountMinor: Long, val atomic: Long) : FiatAmount
        data class Invalid(val reason: Amount.Reason, val atomic: Long? = null) : FiatAmount
    }

    fun fiatAmount(text: String, quote: FiatPricing.Quote, network: Network): FiatAmount {
        if (text.isEmpty()) return FiatAmount.Invalid(Amount.Reason.EMPTY)
        val minor = FiatPricing.parseMinor(text, quote.currency) ?: return FiatAmount.Invalid(Amount.Reason.MALFORMED)
        val atomic = FiatPricing.toAtomic(minor, quote.currency.decimals, quote.rate) ?: return FiatAmount.Invalid(Amount.Reason.MALFORMED)
        return when {
            atomic < MIN_ATOMIC -> FiatAmount.Invalid(Amount.Reason.TOO_LOW, atomic)
            atomic > maxAtomic(network) -> FiatAmount.Invalid(Amount.Reason.TOO_HIGH, atomic)
            else -> FiatAmount.Valid(minor, atomic)
        }
    }

    /** Limit expressed in the fiat currency (rounded outward so the shown bound is always inside the USDC range). */
    fun fiatLimit(atomic: Long, quote: FiatPricing.Quote, roundUp: Boolean): String {
        val (rn, scale) = FiatPricing.parseDecimal(quote.rate) ?: return ""
        val num = java.math.BigInteger.valueOf(atomic).multiply(rn).multiply(java.math.BigInteger.TEN.pow(quote.currency.decimals))
        val den = java.math.BigInteger.TEN.pow(6 + scale)
        val q = num.divide(den).let { if (roundUp && num.mod(den).signum() != 0) it.add(java.math.BigInteger.ONE) else it }
        return FiatPricing.formatWithCode(q.toLong(), quote.currency)
    }
}
