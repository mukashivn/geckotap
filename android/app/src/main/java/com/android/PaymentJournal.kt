package com.android

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/** Raw durable text storage. [write] must be all-or-nothing: after a crash the old or the new text is readable, never a mix. */
interface JournalStorage {
    fun read(): String?
    fun write(text: String)
}

/** Atomic file storage: write temp file, fsync, rename over target. Place the file in `noBackupFilesDir` (never backed up). */
class FileJournalStorage(private val file: File) : JournalStorage {
    private val tmp get() = File(file.parentFile, file.name + ".tmp")

    override fun read(): String? = if (file.exists()) file.readText(Charsets.UTF_8) else null

    override fun write(text: String) {
        file.parentFile?.mkdirs()
        FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        java.nio.file.Files.move(
            tmp.toPath(), file.toPath(),
            java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        )
    }
}

enum class Direction { RECEIVED, PAID }

/** Invoice-level status as projected on this device. */
enum class InvoiceStatus { OPEN, PENDING, CONFIRMED, FINALIZED, EXPIRED }

/** Local attempt progress. UNKNOWN = send outcome ambiguous: never rebuild or resend, resume verification. */
enum class AttemptState(val rank: Int) {
    BUILT(0), SIGNING(1), REJECTED(1), FAILED(1), SUBMITTED(2), UNKNOWN(3), VERIFIED(4);

    /**
     * States after the wallet/network was reached must not regress to an earlier phase. Exception: a sent or ambiguous attempt
     * may become FAILED once the chain proves it can never land (expired blockhash, on-chain error, server rejection).
     */
    fun canBeReplacedBy(next: AttemptState) = next.rank >= rank || (next == FAILED && (this == SUBMITTED || this == UNKNOWN))
}

enum class Commitment(val rank: Int) { CONFIRMED(1), FINALIZED(2) }

enum class Network { MAINNET, DEVNET }

enum class StartTab { PAY, RECEIVE, HISTORY }

/** Invoice created or paid from this device. [wallet] = the device wallet address that owns the record (separation key). */
data class JournalInvoice(
    val id: String,
    val wallet: String,
    val network: Network,
    val direction: Direction,
    val recipient: String,
    val mint: String,
    val amountAtomic: Long,
    val reference: String,
    val label: String?,
    val memo: String?,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val status: InvoiceStatus,
    val external: Boolean = false,
    /** Feature 002: fiat price the USDC amount was derived from. Informational only (not a payment term). */
    val fiat: JournalFiat? = null,
)

/**
 * Fiat details of an invoice: [currency] code, [amountMinor] in its minor units, [rate] fiat per 1 USDC (CoinGecko), [observedAtMs].
 * [kind]: [PRICE] merchant typed the fiat price; [REFERENCE] Worker's fiat value of a USDC-typed invoice (shared by both parties);
 * [PAYER] payer-side snapshot for an external request with no GeckoTap fiat (FR-016).
 */
data class JournalFiat(val currency: String, val amountMinor: Long, val rate: String, val observedAtMs: Long, val kind: String = PRICE) {
    val isPrice get() = kind == PRICE
    companion object {
        const val PRICE = "price"
        const val REFERENCE = "reference"
        const val PAYER = "payer"
    }
}

/** Payer-side attempt. Holds identifiers and progress only: never keys, never seeds, never signed bytes. */
data class JournalAttempt(
    val id: String,
    val invoiceId: String,
    val wallet: String,
    val network: Network,
    val inputMint: String,
    val inputDecimals: Int,
    val estimatedInAtomic: Long?,
    val maxInAtomic: Long?,
    val feeLamports: Long?,
    val rentLamports: Long?,
    val blockhash: String?,
    val lastValidBlockHeight: Long?,
    val signature: String?,
    val state: AttemptState,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

/** Verified receipt keyed by (network, signature). Unavailable values stay null (never invented). */
data class JournalReceipt(
    val network: Network,
    val signature: String,
    val invoiceId: String,
    val wallet: String,
    val slot: Long?,
    val merchantCreditAtomic: Long,
    val commitment: Commitment,
    val payer: String?,
    val debitAtomic: Long?,
    val debitMint: String?,
    val chainFeeLamports: Long?,
    val duplicate: Boolean,
    val late: Boolean,
    val verifiedAtMs: Long,
    /** The chain gave no block time: timeliness is unproven, so the receipt is flagged for manual reconciliation. */
    val timingUnknown: Boolean = false,
)

/** Device-only preferences. Slippage policy is read-only (not stored). */
data class JournalPreferences(
    val onboardingDone: Boolean = false,
    val startTab: StartTab = StartTab.PAY,
    val network: Network = Network.MAINNET,
    val defaultExpirySeconds: Int = DEFAULT_EXPIRY_SECONDS,
    val usdDisplay: Boolean = true,
    /** Feature 002: merchant fiat currency code; "" (or legacy "USDC") = device region default. */
    val pricingCurrency: String = "",
    /** Feature 002: last Receive entry mode, [ENTRY_USDC] (default) or [ENTRY_FIAT]. */
    val entryMode: String = ENTRY_USDC,
) {
    companion object {
        const val ENTRY_USDC = "USDC"
        const val ENTRY_FIAT = "FIAT"
        const val DEFAULT_EXPIRY_SECONDS = 600
        const val MIN_EXPIRY_SECONDS = 60
        const val MAX_EXPIRY_SECONDS = 86_400
    }
}

class JournalCorruptException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/**
 * Durable, device-only journal of invoices, attempts and receipts plus preferences.
 * Every mutation is read-modify-write of the whole document under one lock and persisted atomically through [JournalStorage];
 * if persisting fails the in-memory view is rolled back (the journal never claims what is not on disk).
 * A corrupt document is never overwritten silently: operations throw [JournalCorruptException].
 */
class PaymentJournal(private val storage: JournalStorage) {
    private val lock = Any()

    private class Doc(
        val invoices: LinkedHashMap<String, JournalInvoice> = LinkedHashMap(),
        val attempts: LinkedHashMap<String, JournalAttempt> = LinkedHashMap(),
        val receipts: LinkedHashMap<String, JournalReceipt> = LinkedHashMap(),
        var prefs: JournalPreferences = JournalPreferences(),
    )

    // --- invoices ---------------------------------------------------------------------------------------------------

    /** Upsert by id. Payment terms are immutable: a different term set under an existing id is refused. Status may only move forward. */
    fun upsertInvoice(invoice: JournalInvoice): Unit = mutate { d ->
        val old = d.invoices[invoice.id]
        if (old != null) {
            require(termsOf(old) == termsOf(invoice)) { "invoice ${invoice.id}: payment terms are immutable" }
            d.invoices[invoice.id] = invoice.copy(status = mergeStatus(old.status, invoice.status), createdAtMs = old.createdAtMs, fiat = invoice.fiat ?: old.fiat)
        } else d.invoices[invoice.id] = invoice
    }

    fun invoice(wallet: String, network: Network, id: String): JournalInvoice? = read { d -> d.invoices[id]?.takeIf { it.wallet == wallet && it.network == network } }

    fun invoices(wallet: String, network: Network, direction: Direction? = null): List<JournalInvoice> = read { d ->
        d.invoices.values.filter { it.wallet == wallet && it.network == network && (direction == null || it.direction == direction) }
            .sortedByDescending { it.createdAtMs }
    }

    // --- attempts ---------------------------------------------------------------------------------------------------

    /** Upsert by id; progress never regresses (an UNKNOWN attempt cannot be reset to BUILT) and a known signature is never replaced. */
    fun upsertAttempt(attempt: JournalAttempt): Unit = mutate { d ->
        val old = d.attempts[attempt.id]
        if (old == null) { d.attempts[attempt.id] = attempt; return@mutate }
        require(old.invoiceId == attempt.invoiceId && old.wallet == attempt.wallet && old.network == attempt.network) { "attempt ${attempt.id}: owner is immutable" }
        require(old.signature == null || attempt.signature == null || old.signature == attempt.signature) { "attempt ${attempt.id}: signature is immutable" }
        require(old.state.canBeReplacedBy(attempt.state)) { "attempt ${attempt.id}: ${old.state} cannot move back to ${attempt.state}" }
        d.attempts[attempt.id] = attempt.copy(signature = attempt.signature ?: old.signature, createdAtMs = old.createdAtMs)
    }

    fun attempts(wallet: String, network: Network, invoiceId: String? = null): List<JournalAttempt> = read { d ->
        d.attempts.values.filter { it.wallet == wallet && it.network == network && (invoiceId == null || it.invoiceId == invoiceId) }
            .sortedByDescending { it.createdAtMs }
    }

    /** Attempts that must resume verification after a restart: sent or ambiguous, not yet verified. */
    fun unresolvedAttempts(wallet: String, network: Network): List<JournalAttempt> =
        attempts(wallet, network).filter { it.state == AttemptState.SUBMITTED || it.state == AttemptState.UNKNOWN }

    // --- receipts ---------------------------------------------------------------------------------------------------

    /** Atomic upsert keyed by (network, signature). CONFIRMED may upgrade to FINALIZED, never downgrade; same key under another wallet/invoice is refused. */
    fun upsertReceipt(receipt: JournalReceipt): Unit = mutate { d ->
        val key = receiptKey(receipt.network, receipt.signature)
        val old = d.receipts[key]
        if (old == null) { d.receipts[key] = receipt; return@mutate }
        require(old.wallet == receipt.wallet && old.invoiceId == receipt.invoiceId) { "receipt ${receipt.signature}: already recorded for another invoice/wallet" }
        val commitment = if (receipt.commitment.rank >= old.commitment.rank) receipt.commitment else old.commitment
        d.receipts[key] = receipt.copy(
            commitment = commitment,
            slot = receipt.slot ?: old.slot,
            payer = receipt.payer ?: old.payer,
            debitAtomic = receipt.debitAtomic ?: old.debitAtomic,
            debitMint = receipt.debitMint ?: old.debitMint,
            chainFeeLamports = receipt.chainFeeLamports ?: old.chainFeeLamports,
            duplicate = old.duplicate || receipt.duplicate,
            late = old.late || receipt.late,
            timingUnknown = old.timingUnknown || receipt.timingUnknown,
        )
    }

    fun receipt(wallet: String, network: Network, signature: String): JournalReceipt? =
        read { d -> d.receipts[receiptKey(network, signature)]?.takeIf { it.wallet == wallet } }

    fun receipts(wallet: String, network: Network, invoiceId: String? = null): List<JournalReceipt> = read { d ->
        d.receipts.values.filter { it.wallet == wallet && it.network == network && (invoiceId == null || it.invoiceId == invoiceId) }
            .sortedByDescending { it.verifiedAtMs }
    }

    // --- preferences ------------------------------------------------------------------------------------------------

    fun preferences(): JournalPreferences = read { it.prefs }

    /** Changing the default expiry affects future invoices only; stored invoices keep their own deadline. */
    fun updatePreferences(change: (JournalPreferences) -> JournalPreferences): Unit = mutate { d ->
        val next = change(d.prefs)
        require(next.defaultExpirySeconds in JournalPreferences.MIN_EXPIRY_SECONDS..JournalPreferences.MAX_EXPIRY_SECONDS) { "expiry out of range" }
        d.prefs = next
    }

    // --- internals --------------------------------------------------------------------------------------------------

    private fun <T> read(block: (Doc) -> T): T = synchronized(lock) { block(load()) }

    private fun mutate(block: (Doc) -> Unit) = synchronized(lock) {
        val d = load()
        block(d)
        storage.write(encode(d)) // throws => nothing was changed: `load()` re-reads the previous durable document
    }

    private fun load(): Doc {
        val text = storage.read() ?: return Doc()
        return try { decode(text) } catch (e: Exception) { throw JournalCorruptException("journal unreadable; not overwriting", e) }
    }

    private fun receiptKey(network: Network, signature: String) = "${network.name}:$signature"

    private fun termsOf(i: JournalInvoice) = listOf(i.wallet, i.network, i.direction, i.recipient, i.mint, i.amountAtomic, i.reference, i.label, i.memo, i.expiresAtMs, i.external)

    private fun mergeStatus(old: InvoiceStatus, next: InvoiceStatus): InvoiceStatus {
        fun rank(s: InvoiceStatus) = when (s) { InvoiceStatus.OPEN -> 0; InvoiceStatus.EXPIRED -> 1; InvoiceStatus.PENDING -> 2; InvoiceStatus.CONFIRMED -> 3; InvoiceStatus.FINALIZED -> 4 }
        return if (rank(next) >= rank(old)) next else old
    }

    private fun encode(d: Doc): String = JSONObject()
        .put("version", 1)
        .put("invoices", JSONArray().also { a -> d.invoices.values.forEach { a.put(it.toJson()) } })
        .put("attempts", JSONArray().also { a -> d.attempts.values.forEach { a.put(it.toJson()) } })
        .put("receipts", JSONArray().also { a -> d.receipts.values.forEach { a.put(it.toJson()) } })
        .put("preferences", d.prefs.toJson())
        .toString()

    private fun decode(text: String): Doc {
        val o = JSONObject(text)
        check(o.getInt("version") == 1) { "unsupported journal version" }
        val d = Doc()
        o.getJSONArray("invoices").let { a -> for (i in 0 until a.length()) a.getJSONObject(i).toInvoice().also { d.invoices[it.id] = it } }
        o.getJSONArray("attempts").let { a -> for (i in 0 until a.length()) a.getJSONObject(i).toAttempt().also { d.attempts[it.id] = it } }
        o.getJSONArray("receipts").let { a -> for (i in 0 until a.length()) a.getJSONObject(i).toReceipt().also { d.receipts[receiptKey(it.network, it.signature)] = it } }
        d.prefs = o.getJSONObject("preferences").toPrefs()
        return d
    }
}

private fun JSONObject.optStr(k: String): String? = if (isNull(k)) null else getString(k)
private fun JSONObject.optLongOrNull(k: String): Long? = if (isNull(k)) null else getLong(k)
private fun JSONObject.putNullable(k: String, v: Any?): JSONObject = put(k, v ?: JSONObject.NULL)

private fun JournalInvoice.toJson() = JSONObject().put("id", id).put("wallet", wallet).put("network", network.name).put("direction", direction.name)
    .put("recipient", recipient).put("mint", mint).put("amountAtomic", amountAtomic.toString()).put("reference", reference)
    .putNullable("label", label).putNullable("memo", memo).put("createdAtMs", createdAtMs).put("expiresAtMs", expiresAtMs)
    .put("status", status.name).put("external", external)
    .also { o -> fiat?.let { o.put("fiat", JSONObject().put("currency", it.currency).put("amountMinor", it.amountMinor.toString()).put("rate", it.rate).put("observedAtMs", it.observedAtMs).put("kind", it.kind)) } }

private fun JSONObject.toInvoice() = JournalInvoice(
    getString("id"), getString("wallet"), Network.valueOf(getString("network")), Direction.valueOf(getString("direction")),
    getString("recipient"), getString("mint"), getString("amountAtomic").toLong(), getString("reference"), optStr("label"), optStr("memo"),
    getLong("createdAtMs"), getLong("expiresAtMs"), InvoiceStatus.valueOf(getString("status")), getBoolean("external"),
    optJSONObject("fiat")?.let { JournalFiat(it.getString("currency"), it.getString("amountMinor").toLong(), it.getString("rate"), it.getLong("observedAtMs"), it.optString("kind", JournalFiat.PRICE).ifEmpty { JournalFiat.PRICE }) },
)

private fun JournalAttempt.toJson() = JSONObject().put("id", id).put("invoiceId", invoiceId).put("wallet", wallet).put("network", network.name)
    .put("inputMint", inputMint).put("inputDecimals", inputDecimals)
    .putNullable("estimatedInAtomic", estimatedInAtomic?.toString()).putNullable("maxInAtomic", maxInAtomic?.toString())
    .putNullable("feeLamports", feeLamports).putNullable("rentLamports", rentLamports)
    .putNullable("blockhash", blockhash).putNullable("lastValidBlockHeight", lastValidBlockHeight).putNullable("signature", signature)
    .put("state", state.name).put("createdAtMs", createdAtMs).put("updatedAtMs", updatedAtMs)

private fun JSONObject.toAttempt() = JournalAttempt(
    getString("id"), getString("invoiceId"), getString("wallet"), Network.valueOf(getString("network")),
    getString("inputMint"), getInt("inputDecimals"), optStr("estimatedInAtomic")?.toLong(), optStr("maxInAtomic")?.toLong(),
    optLongOrNull("feeLamports"), optLongOrNull("rentLamports"), optStr("blockhash"), optLongOrNull("lastValidBlockHeight"), optStr("signature"),
    AttemptState.valueOf(getString("state")), getLong("createdAtMs"), getLong("updatedAtMs"),
)

private fun JournalReceipt.toJson() = JSONObject().put("network", network.name).put("signature", signature).put("invoiceId", invoiceId).put("wallet", wallet)
    .putNullable("slot", slot).put("merchantCreditAtomic", merchantCreditAtomic.toString()).put("commitment", commitment.name)
    .putNullable("payer", payer).putNullable("debitAtomic", debitAtomic?.toString()).putNullable("debitMint", debitMint)
    .putNullable("chainFeeLamports", chainFeeLamports).put("duplicate", duplicate).put("late", late).put("verifiedAtMs", verifiedAtMs).put("timingUnknown", timingUnknown)

private fun JSONObject.toReceipt() = JournalReceipt(
    Network.valueOf(getString("network")), getString("signature"), getString("invoiceId"), getString("wallet"),
    optLongOrNull("slot"), getString("merchantCreditAtomic").toLong(), Commitment.valueOf(getString("commitment")),
    optStr("payer"), optStr("debitAtomic")?.toLong(), optStr("debitMint"), optLongOrNull("chainFeeLamports"),
    getBoolean("duplicate"), getBoolean("late"), getLong("verifiedAtMs"), optBoolean("timingUnknown", false),
)

private fun JournalPreferences.toJson() = JSONObject().put("onboardingDone", onboardingDone).put("startTab", startTab.name)
    .put("network", network.name).put("defaultExpirySeconds", defaultExpirySeconds).put("usdDisplay", usdDisplay).put("pricingCurrency", pricingCurrency).put("entryMode", entryMode)

private fun JSONObject.toPrefs() = JournalPreferences(
    getBoolean("onboardingDone"), StartTab.valueOf(getString("startTab")), Network.valueOf(getString("network")),
    getInt("defaultExpirySeconds"), getBoolean("usdDisplay"), optString("pricingCurrency", ""),
    // Early 002 builds stored a fiat pricingCurrency to mean "price in fiat"; keep that choice as FIAT entry.
    optString("entryMode", "").ifEmpty {
        if (FiatPricing.Currency.fromCode(optString("pricingCurrency", "")).isFiat) JournalPreferences.ENTRY_FIAT else JournalPreferences.ENTRY_USDC
    },
)
