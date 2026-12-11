package com.android

internal object SwapReviewPolicy {
    // Only explicitly opted-in debug builds can rehearse Mainnet swaps.
    const val LIVE_SWAP_ENABLED = BuildConfig.LIVE_SWAP_ENABLED
    const val REVIEW_WINDOW_MS = 20_000L

    private val swapDecimals = mapOf(
        SwapVerifier.NATIVE_MINT to 9,
        "Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB" to 6,
        "JUPyiwrYJFskUPiHa7hkeR8VUtAeFoSYbKedZNsDvCN" to 6,
        "DezXAZ8z7PnrnRJjz3wXBoRgixCa6xjnB7YaB1pPB263" to 5,
    )

    fun select(network: Network, usdc: String, mint: String, options: List<PayOption>?, swapsEnabled: Boolean,
               now: Long, expiresAt: Long): PayOption? {
        if (now >= expiresAt) return null
        if (mint == usdc) {
            val direct = options?.firstOrNull { it.direct }
            return when {
                direct?.eligible == false -> null
                direct != null -> direct.copy(mint = usdc, symbol = "USDC", decimals = 6)
                else -> PayOption(usdc, "USDC", 6, true, true, emptyList(), null, null)
            }
        }
        if (network != Network.MAINNET || !swapsEnabled) return null
        val decimals = swapDecimals[mint] ?: return null
        return options?.singleOrNull { it.mint == mint && !it.direct && it.eligible }?.copy(
            symbol = HistoryModel.tokenSymbolForMint(mint, network), decimals = decimals,
        )
    }

    /** Route identity is the verified fingerprint, not DEX labels (same labels can hide different pools). */
    fun requiresReReview(approved: ReviewModel.Terms, approvedRoute: String?, fresh: ReviewModel.Terms, freshRoute: String?) =
        approvedRoute != freshRoute || ReviewModel.requiresReReview(approved, fresh)

    /** Diagnostic: names of changed fields (amounts/fees only, never addresses). Empty when nothing needs re-review. */
    fun reReviewReasons(approved: ReviewModel.Terms, approvedRoute: String?, fresh: ReviewModel.Terms, freshRoute: String?): String = buildList {
        if (approvedRoute != freshRoute) add("route")
        val a = approved.maxInAtomic
        val f = fresh.maxInAtomic
        if ((a == null) != (f == null) || (a != null && f != null && f > a)) add("maxIn $a->$f")
        if (approved.feeLamports != fresh.feeLamports) add("fee ${approved.feeLamports}->${fresh.feeLamports}")
        if (approved.rentLamports != fresh.rentLamports) add("rent ${approved.rentLamports}->${fresh.rentLamports}")
        if (approved.recipient != fresh.recipient) add("recipient")
        if (approved.mint != fresh.mint) add("mint")
        if (approved.inputMint != fresh.inputMint) add("inputMint")
        if (approved.amountAtomic != fresh.amountAtomic) add("amount")
    }.joinToString(" ")
}
