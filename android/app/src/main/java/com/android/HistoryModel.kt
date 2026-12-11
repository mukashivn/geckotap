package com.android

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Pure History & Receipt projection, day grouping, and public-only share allowlist (unit tested). */
object HistoryModel {
    enum class BadgeStatus(val label: String) {
        FINALIZED("Finalized"),
        CONFIRMED("Confirmed"),
        PENDING("Pending"),
        EXPIRED("Expired"),
        FAILED("Failed"),
        LATE("Late"),
        DUPLICATE("Duplicate"),
    }

    data class HistoryEntry(
        val invoice: JournalInvoice,
        val primaryReceipt: JournalReceipt?,
        val latestAttempt: JournalAttempt?,
        val status: BadgeStatus,
        val flags: List<BadgeStatus>,
        val timestampMs: Long,
        val counterparty: String,
        val inputSymbol: String,
    )

    data class DayGroup(
        val header: String,
        val entries: List<HistoryEntry>,
    )

    /** Strict allowlist of public, non-private fields eligible for shared receipt images (W46, T026). */
    data class ShareableReceipt(
        val statusLabel: String,
        val flagLabels: List<String>,
        val amountUsdcText: String,
        val toAddress: String,
        val fromAddress: String?,
        val paidWithText: String?,
        val networkFeeText: String? = null,
        val networkLabel: String,
        val referenceLabel: String,
        val signature: String?,
        val explorerUrl: String?,
        val slotText: String?,
        val utcTimestampText: String,
    ) {
        /** Public key-value lines rendered on the shareable receipt image. Never includes notes, internal IDs, or private state. */
        fun publicRows(): List<Pair<String, String>> = buildList {
            add("To" to ShellModel.shortAddress(toAddress))
            fromAddress?.let { add("From" to ShellModel.shortAddress(it)) }
            paidWithText?.let { add("Paid with" to it) }
            networkFeeText?.let { add("Network fee" to it) }
            add("Network" to networkLabel)
            add("Reference" to referenceLabel)
            signature?.let { add("Signature" to ShellModel.shortAddress(it)) }
            add("Date" to utcTimestampText)
        }
    }

    enum class HeroTone { SUCCESS, WARN, ERROR, NEUTRAL }
    enum class HeroKind { FINALIZED, CONFIRMED, PENDING, EXPIRED, FAILED, FLAGGED }
    data class ReceiptHero(val kind: HeroKind, val tone: HeroTone)

    /** Maps receipt badge status + flags to a status-accurate hero icon & color tone (late/duplicate flags win). */
    fun receiptHero(status: BadgeStatus, flags: List<BadgeStatus>): ReceiptHero {
        if (flags.isNotEmpty()) return ReceiptHero(HeroKind.FLAGGED, HeroTone.WARN)
        return when (status) {
            BadgeStatus.FINALIZED -> ReceiptHero(HeroKind.FINALIZED, HeroTone.SUCCESS)
            BadgeStatus.CONFIRMED -> ReceiptHero(HeroKind.CONFIRMED, HeroTone.SUCCESS)
            BadgeStatus.PENDING -> ReceiptHero(HeroKind.PENDING, HeroTone.NEUTRAL)
            BadgeStatus.EXPIRED -> ReceiptHero(HeroKind.EXPIRED, HeroTone.WARN)
            BadgeStatus.FAILED -> ReceiptHero(HeroKind.FAILED, HeroTone.ERROR)
            BadgeStatus.LATE, BadgeStatus.DUPLICATE -> ReceiptHero(HeroKind.FLAGGED, HeroTone.WARN)
        }
    }

    /** Formats a settled debit amount + mint as `amount SYMBOL` (e.g. `1.5 USDC`), or null when missing. */
    fun paidWithText(debitAtomic: Long?, debitMint: String?, network: Network): String? {
        if (debitAtomic == null || debitMint.isNullOrBlank()) return null
        val dec = when (debitMint) {
            "So11111111111111111111111111111111111111112" -> 9
            "DezXAZ8z7PnrnRJjz3wXBoRgixCa6xjnB7YaB1pPB263" -> 5
            else -> 6
        }
        return "${ReviewModel.displayOrZero(debitAtomic, dec)} ${tokenSymbolForMint(debitMint, network)}"
    }

    fun tokenSymbolForMint(mint: String, network: Network): String {
        val usdcMint = SolanaPay.USDC.getValue(if (network == Network.MAINNET) SolanaPay.Network.MAINNET else SolanaPay.Network.DEVNET).mint
        return when (mint) {
            usdcMint -> "USDC"
            "So11111111111111111111111111111111111111112" -> "SOL"
            "Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB" -> "USDT"
            "JUPyiwrYJFskUPiHa7hkeR8VUtAeFoSYbKedZNsDvCN" -> "JUP"
            "DezXAZ8z7PnrnRJjz3wXBoRgixCa6xjnB7YaB1pPB263" -> "BONK"
            else -> ShellModel.shortAddress(mint)
        }
    }

    /** Builds chronological local day groups (`TODAY`, `YESTERDAY`, or date) for one `(wallet, network, direction)`. */
    fun buildGroups(
        journal: PaymentJournal,
        wallet: String,
        network: Network,
        direction: Direction,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<DayGroup> {
        val invoices = journal.invoices(wallet, network, direction)
        if (invoices.isEmpty()) return emptyList()
        val receiptsByInv = journal.receipts(wallet, network).groupBy { it.invoiceId }
        val attemptsByInv = journal.attempts(wallet, network).groupBy { it.invoiceId }

        val entries = invoices.map { inv ->
            val recs = receiptsByInv[inv.id].orEmpty()
            val primary = recs.firstOrNull { !it.duplicate && !it.late && !it.timingUnknown } ?: recs.firstOrNull()
            val attempt = attemptsByInv[inv.id].orEmpty().firstOrNull()
            val expiredByClock = inv.status == InvoiceStatus.OPEN && nowMs >= inv.expiresAtMs

            val flags = buildList {
                if (recs.any { it.late || it.timingUnknown }) add(BadgeStatus.LATE)
                if (recs.any { it.duplicate }) add(BadgeStatus.DUPLICATE)
            }
            val badge = when {
                inv.status == InvoiceStatus.FINALIZED -> BadgeStatus.FINALIZED
                inv.status == InvoiceStatus.CONFIRMED -> BadgeStatus.CONFIRMED
                inv.status == InvoiceStatus.PENDING -> BadgeStatus.PENDING
                primary != null -> if (primary.commitment == Commitment.FINALIZED) BadgeStatus.FINALIZED else BadgeStatus.CONFIRMED
                inv.status == InvoiceStatus.EXPIRED || expiredByClock -> BadgeStatus.EXPIRED
                attempt?.state == AttemptState.FAILED || attempt?.state == AttemptState.REJECTED -> BadgeStatus.FAILED
                else -> BadgeStatus.PENDING
            }
            val ts = primary?.verifiedAtMs ?: attempt?.updatedAtMs ?: inv.createdAtMs
            val counterparty = if (direction == Direction.RECEIVED) primary?.payer ?: inv.recipient else inv.recipient
            val mintForIcon = primary?.debitMint ?: attempt?.inputMint ?: inv.mint
            HistoryEntry(
                invoice = inv,
                primaryReceipt = primary,
                latestAttempt = attempt,
                status = badge,
                flags = flags,
                timestampMs = ts,
                counterparty = counterparty,
                inputSymbol = tokenSymbolForMint(mintForIcon, network),
            )
        }.sortedByDescending { it.timestampMs }

        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val yesterday = today.minusDays(1)
        val dateFmt = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US)

        return entries
            .groupBy { entry -> Instant.ofEpochMilli(entry.timestampMs).atZone(zone).toLocalDate() }
            .entries
            .sortedByDescending { it.key }
            .map { (date, list) ->
                val header = when (date) {
                    today -> "TODAY"
                    yesterday -> "YESTERDAY"
                    else -> dateFmt.format(date).uppercase(Locale.US)
                }
                DayGroup(header = header, entries = list)
            }
    }

    fun findEntry(
        journal: PaymentJournal,
        wallet: String,
        network: Network,
        direction: Direction,
        invoiceId: String,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): HistoryEntry? = buildGroups(journal, wallet, network, direction, nowMs, zone)
        .asSequence()
        .flatMap { it.entries.asSequence() }
        .firstOrNull { it.invoice.id == invoiceId }

    /** Formats full precision amount for receipt & shared receipt (`0.010001 USDC`, never rounded `0.01 USDC`). */
    fun exactUsdcText(amountAtomic: Long): String = "${ReviewModel.display(amountAtomic)} USDC"

    fun formatLocalTime(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        DateTimeFormatter.ofPattern("HH:mm", Locale.US).withZone(zone).format(Instant.ofEpochMilli(ms))

    fun formatUtcTimestamp(ms: Long): String =
        DateTimeFormatter.ofPattern("d MMM yyyy HH:mm 'UTC'", Locale.US)
            .withZone(ZoneId.of("UTC"))
            .format(Instant.ofEpochMilli(ms))

    /** Builds [ShareableReceipt] strictly from public transaction data (no internal UUID, label/note, or session secrets). */
    fun toShareableReceipt(entry: HistoryEntry): ShareableReceipt {
        val inv = entry.invoice
        val rec = entry.primaryReceipt
        val paidWith = if (inv.direction == Direction.PAID) paidWithText(rec?.debitAtomic, rec?.debitMint, inv.network) else null

        val networkFeeText = rec?.chainFeeLamports?.let { "${ReviewModel.lamportsToSol(it)} SOL" }
        val sig = rec?.signature
        val explorerUrl = sig?.let { solscanTxUrl(it, inv.network) }
        val slotText = rec?.slot?.let { String.format(Locale.US, "%,d", it) }

        return ShareableReceipt(
            statusLabel = entry.status.label,
            flagLabels = entry.flags.map { it.label },
            amountUsdcText = exactUsdcText(rec?.merchantCreditAtomic ?: inv.amountAtomic),
            toAddress = inv.recipient,
            fromAddress = rec?.payer,
            paidWithText = paidWith,
            networkFeeText = networkFeeText,
            networkLabel = if (inv.network == Network.MAINNET) "Mainnet" else "Devnet",
            referenceLabel = "#${inv.reference.take(6)}",
            signature = sig,
            explorerUrl = explorerUrl,
            slotText = slotText,
            utcTimestampText = formatUtcTimestamp(entry.timestampMs),
        )
    }
}
