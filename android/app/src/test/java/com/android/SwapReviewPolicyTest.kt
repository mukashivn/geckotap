package com.android

import org.junit.Assert.*
import org.junit.Test

class SwapReviewPolicyTest {
    private val usdc = SolanaPay.USDC.getValue(SolanaPay.Network.MAINNET).mint
    private val sol = "So11111111111111111111111111111111111111112"
    private val direct = PayOption(usdc, "USDC", 6, true, true, emptyList(), null, null)
    private val swap = PayOption(sol, "SOL", 9, false, true, emptyList(), null, null)

    @Test fun selectedMintNeverFallsBackToDirect() {
        assertEquals(sol, SwapReviewPolicy.select(Network.MAINNET, usdc, sol, listOf(direct, swap), true, 99, 100)?.mint)
        assertNull(SwapReviewPolicy.select(Network.MAINNET, usdc, sol, listOf(direct), true, 99, 100))
        assertNull(SwapReviewPolicy.select(Network.MAINNET, usdc, sol, listOf(direct, swap.copy(eligible = false)), true, 99, 100))
    }

    @Test fun blocksExpiredDisabledAndDevnetSwap() {
        assertNull(SwapReviewPolicy.select(Network.MAINNET, usdc, sol, listOf(swap), true, 100, 100))
        assertNull(SwapReviewPolicy.select(Network.MAINNET, usdc, sol, listOf(swap), false, 99, 100))
        val devUsdc = SolanaPay.USDC.getValue(SolanaPay.Network.DEVNET).mint
        assertNull(SwapReviewPolicy.select(Network.DEVNET, devUsdc, sol, listOf(swap), true, 99, 100))
        assertEquals(devUsdc, SwapReviewPolicy.select(Network.DEVNET, devUsdc, devUsdc, null, false, 99, 100)?.mint)
    }

    @Test fun changedRouteOrProtectedTermsNeedNewReview() {
        val terms = ReviewModel.Terms("recipient", usdc, 100, sol, 10, 5000, 0)
        val expected = "route-a"
        assertFalse(SwapReviewPolicy.requiresReReview(terms, expected, terms.copy(maxInAtomic = 9), expected))
        assertTrue(SwapReviewPolicy.requiresReReview(terms, expected, terms.copy(maxInAtomic = 11), expected))
        assertTrue(SwapReviewPolicy.requiresReReview(terms, expected, terms.copy(feeLamports = 5001), expected))
        assertTrue(SwapReviewPolicy.requiresReReview(terms, expected, terms, "route-b"))
        assertTrue(SwapReviewPolicy.requiresReReview(terms, expected, terms, null))
    }

    @Test fun reReviewReasonsNameChangedFieldsWithoutAddresses() {
        val terms = ReviewModel.Terms("recipient", usdc, 100, sol, 10, 5000, 0)
        assertEquals("", SwapReviewPolicy.reReviewReasons(terms, "r", terms.copy(maxInAtomic = 9), "r"))
        val reasons = SwapReviewPolicy.reReviewReasons(terms, "r", terms.copy(maxInAtomic = 11, feeLamports = 5001, recipient = "x"), "q")
        assertEquals("route maxIn 10->11 fee 5000->5001 recipient", reasons)
        assertFalse(reasons.contains("x "))
    }
}
