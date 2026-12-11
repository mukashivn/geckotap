package com.android

/** Pure payer-side review rules (no Android types; unit tested). Zero tolerance: nothing above what the payer approved is ever signed. */
object ReviewModel {
    const val DECIMALS = 6

    /** Everything the payer approved on the review screen. */
    data class Terms(
        val recipient: String,
        val mint: String,
        val amountAtomic: Long,
        val inputMint: String,
        /** Binding maximum input (atomic units of [inputMint]); null on the direct-USDC path (input == amount). */
        val maxInAtomic: Long?,
        val feeLamports: Long,
        val rentLamports: Long,
    )

    /**
     * True when [fresh] differs from [approved] in any way that needs a new review:
     * maximum input above the approved ceiling (equal passes, lower passes), or any change of recipient, amount, mint,
     * input token, fee or rent (in either direction).
     */
    fun requiresReReview(approved: Terms, fresh: Terms): Boolean {
        if (fresh.recipient != approved.recipient || fresh.mint != approved.mint || fresh.inputMint != approved.inputMint) return true
        if (fresh.amountAtomic != approved.amountAtomic) return true
        if (fresh.feeLamports != approved.feeLamports || fresh.rentLamports != approved.rentLamports) return true
        val a = approved.maxInAtomic
        val f = fresh.maxInAtomic
        if ((a == null) != (f == null)) return true
        return a != null && f != null && f > a
    }

    /** Rent-exempt minimum of a 165-byte token account (lamports). */
    const val ATA_RENT_LAMPORTS = 2_039_280L

    /**
     * Rent the payer pays for creating the merchant's USDC account. The Worker's figure is only accepted when it matches
     * what the verified transaction does: [createsMerchantAta] needs exactly [ATA_RENT_LAMPORTS], otherwise none.
     */
    fun rentFor(createsMerchantAta: Boolean, workerRentLamports: Long): Long {
        val expected = if (createsMerchantAta) ATA_RENT_LAMPORTS else 0L
        check(workerRentLamports == expected) { "Worker rent $workerRentLamports does not match the verified transaction (expected $expected)" }
        return expected
    }

    /** Total SOL cost the payer sees besides the payment: base fee + priority fee + rent (all lamports). */
    fun totalSolLamports(t: Terms): Long = t.feeLamports + t.rentLamports

    /** `0.005 SOL` style, full precision (never rounded). */
    fun lamportsToSol(lamports: Long): String {
        val s = java.math.BigDecimal.valueOf(lamports, 9).stripTrailingZeros().toPlainString()
        return s
    }

    /** Full precision, trailing zeros trimmed only (`0.010001` is never shown as `0.01`). */
    fun display(atomic: Long, decimals: Int = DECIMALS): String = SolanaPay.formatAmount(atomic, decimals)

    /** Balance display: zero is a valid balance (unlike an amount). */
    fun displayOrZero(atomic: Long, decimals: Int): String = if (atomic <= 0L) "0" else SolanaPay.formatAmount(atomic, decimals)

    /** A blockhash is unusable when no block is left to land in. */
    fun isStale(blocksLeft: Long): Boolean = blocksLeft <= 0

    enum class SendState { NOT_SENT, SENT, UNKNOWN }

    enum class Next {
        PROCEED,

        /** Discard the signed bytes and show a new review. */
        NEW_REVIEW,

        /** Blockhash only expired and nothing was sent: rebuild, re-verify unchanged terms, ask the wallet once more. */
        REBUILD,

        /** The send outcome is not known: look the signature up. Never re-sign, never rebuild. */
        LOOKUP_ONLY,
    }

    const val MAX_EXTRA_SIGN_REQUESTS = 1

    enum class ChainPhase { SENDING, CONFIRMING, VERIFYING }

    data class ChainStepState(val label: String, val done: Boolean, val active: Boolean)

    fun chainSteps(phase: ChainPhase): List<ChainStepState> = listOf(
        ChainStepState("Approved", done = true, active = false),
        ChainStepState("Sent", done = phase != ChainPhase.SENDING, active = phase == ChainPhase.SENDING),
        ChainStepState("Confirming", done = phase == ChainPhase.VERIFYING, active = phase == ChainPhase.CONFIRMING),
        ChainStepState("Complete", done = false, active = phase == ChainPhase.VERIFYING),
    )

    /** Three-case expiry rule. [extraSignRequests] = sign requests already made beyond the first for this approval. */
    fun nextAfterDelay(quoteExpired: Boolean, blockhashExpired: Boolean, sendState: SendState, extraSignRequests: Int): Next = when {
        sendState != SendState.NOT_SENT -> Next.LOOKUP_ONLY
        quoteExpired -> Next.NEW_REVIEW
        blockhashExpired -> if (extraSignRequests < MAX_EXTRA_SIGN_REQUESTS) Next.REBUILD else Next.NEW_REVIEW
        else -> Next.PROCEED
    }
}
