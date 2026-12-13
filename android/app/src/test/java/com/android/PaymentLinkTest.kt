package com.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** T023 Part 1: strict link parsing as the payer sees it (bad precision, wrong mint/network, duplicates, range). */
class PaymentLinkTest {
    private val merchant = "7RC8rc3AXNVZ45yyyPkoMTbQetBFfsZwNpoPDz8QUvN2"
    private val reference = "BLfsUufPqwHpTP8fkxLXGd8DrAoopAi3BEEQ8G6dubjC"
    private val devUsdc = SolanaPay.USDC.getValue(SolanaPay.Network.DEVNET).mint
    private val mainUsdc = SolanaPay.USDC.getValue(SolanaPay.Network.MAINNET).mint

    private fun link(amount: String = "0.10", mint: String = devUsdc, extra: String = "") =
        "solana:$merchant?amount=$amount&spl-token=$mint&reference=$reference$extra"

    private fun invalid(text: String, network: Network = Network.DEVNET): PayLink.Result.Invalid =
        PayLink.parse(text, network) as? PayLink.Result.Invalid ?: fail("accepted: $text").let { throw AssertionError() }

    @Test
    fun validLinkParsesWithExactAtomicAmount() {
        val r = (PayLink.parse(link("0.010001"), Network.DEVNET) as PayLink.Result.Valid).request
        assertEquals(10_001L, r.amountAtomic)
        assertEquals(merchant, r.recipient)
        assertEquals(reference, r.reference)
    }

    @Test
    fun badPrecisionIsRejectedNotRounded() {
        assertEquals("BAD_AMOUNT", invalid(link("0.1234567")).code)
        assertEquals("BAD_AMOUNT", invalid(link("1e-1")).code)
        assertEquals("BAD_AMOUNT", invalid(link("-1")).code)
        assertEquals("BAD_AMOUNT", invalid(link("0.")).code)
        assertEquals("BAD_AMOUNT", invalid(link("0")).code)
    }

    @Test
    fun wrongMintIsRejected() {
        assertEquals("MINT_NOT_ALLOWED", invalid(link(mint = "So11111111111111111111111111111111111111112")).code)
        assertEquals("WRONG_NETWORK", invalid(link(mint = mainUsdc), Network.DEVNET).code)
        assertEquals("MISSING_SPL_TOKEN", invalid("solana:$merchant?amount=0.1&reference=$reference").code)
    }

    @Test
    fun wrongNetworkIsRejectedOnBothNetworks() {
        assertEquals("WRONG_NETWORK", invalid(link(mint = devUsdc), Network.MAINNET).code)
        assertEquals("WRONG_NETWORK", invalid(link(mint = mainUsdc), Network.DEVNET).code)
        assertTrue(PayLink.parse(link(mint = mainUsdc), Network.MAINNET) is PayLink.Result.Valid)
    }

    @Test
    fun usdcOfTheOtherNetworkIsWrongNetworkWithSwitchHint() {
        val onDevnet = invalid(link(mint = mainUsdc), Network.DEVNET)
        assertEquals("WRONG_NETWORK", onDevnet.code)
        assertTrue(onDevnet.message, onDevnet.message.contains("Mainnet") && onDevnet.message.contains("Devnet") && onDevnet.message.contains("Switch"))
        val onMainnet = invalid(link(mint = devUsdc), Network.MAINNET)
        assertEquals("WRONG_NETWORK", onMainnet.code)
        assertTrue(onMainnet.message, onMainnet.message.contains("Devnet") && onMainnet.message.contains("Mainnet"))
        // Any other mint stays a plain "not USDC" rejection.
        assertEquals("MINT_NOT_ALLOWED", invalid(link(mint = "So11111111111111111111111111111111111111112")).code)
        assertEquals(FailureKind.WRONG_NETWORK, PaymentStatus.linkFailure("WRONG_NETWORK"))
    }

    @Test
    fun expiredOrClosedRequestGetsItsOwnMessageNotAConnectionError() {
        assertEquals(null, PaymentStatus.requestClosedMessage("OPEN"))
        val expired = PaymentStatus.requestClosedMessage("EXPIRED")!!
        assertTrue(expired, expired.contains("expired") && !expired.contains("connection"))
        for (s in listOf("PAID", "CLOSED", "CANCELLED")) {
            val m = PaymentStatus.requestClosedMessage(s)!!
            assertTrue(m, m.contains("no longer open") && !m.contains("connection"))
        }
    }

    @Test
    fun duplicateAndUnknownParamsAreRejected() {
        assertEquals("DUPLICATE_PARAM", invalid(link(extra = "&amount=0.2")).code)
        assertEquals("DUPLICATE_PARAM", invalid(link(extra = "&spl-token=$devUsdc")).code)
        assertEquals("MULTIPLE_REFERENCES", invalid(link(extra = "&reference=$merchant")).code)
        assertEquals("UNKNOWN_PARAM", invalid(link(extra = "&callback=https://evil.example")).code)
    }

    @Test
    fun amountOutsideProductRangeIsRejected() {
        assertEquals("AMOUNT_OUT_OF_RANGE", invalid(link("0.009999")).code)
        assertEquals("AMOUNT_OUT_OF_RANGE", invalid(link("1000000.000001")).code)
        assertTrue(PayLink.parse(link("0.01"), Network.DEVNET) is PayLink.Result.Valid)
        assertTrue(PayLink.parse(link("20"), Network.DEVNET) is PayLink.Result.Valid)
    }

    @Test
    fun notSolanaPayOrTransactionRequestIsRejected() {
        assertEquals("EMPTY", invalid("   ").code)
        assertEquals("NOT_SOLANA_URL", invalid("https://example.com/pay").code)
        assertEquals("TRANSACTION_REQUEST_UNSUPPORTED", invalid("solana:https://example.com/api").code)
        assertEquals("BAD_RECIPIENT", invalid("solana:notakey?amount=0.1&spl-token=$devUsdc&reference=$reference").code)
        assertEquals("MISSING_REFERENCE", invalid("solana:$merchant?amount=0.1&spl-token=$devUsdc").code)
    }

    @Test
    fun everyRejectionHasAUserMessage() {
        val codes = listOf("BAD_AMOUNT", "MINT_NOT_ALLOWED", "DUPLICATE_PARAM", "NOT_SOLANA_URL", "MISSING_REFERENCE", "AMOUNT_OUT_OF_RANGE")
        codes.forEach { assertTrue(it, PayLink.message(it, Network.DEVNET).isNotBlank()) }
        assertTrue(PayLink.message("MINT_NOT_ALLOWED", Network.MAINNET).contains("Mainnet"))
    }

    @Test
    fun reviewRentMustMatchVerifiedTransaction() {
        assertEquals(0L, ReviewModel.rentFor(false, 0))
        assertEquals(2_039_280L, ReviewModel.rentFor(true, 2_039_280))
        try { ReviewModel.rentFor(false, 2_039_280); fail("accepted rent for a tx that creates nothing") } catch (e: IllegalStateException) { /* expected */ }
        try { ReviewModel.rentFor(true, 1); fail("accepted wrong rent") } catch (e: IllegalStateException) { /* expected */ }
        assertEquals("0.00203928", ReviewModel.lamportsToSol(2_039_280))
        assertEquals("0.000005", ReviewModel.lamportsToSol(5_000))
        val t = ReviewModel.Terms("r", "m", 1, "m", null, 5_000L, 2_039_280L)
        assertEquals(2_044_280L, ReviewModel.totalSolLamports(t))
        assertEquals("0.00204428", ReviewModel.lamportsToSol(ReviewModel.totalSolLamports(t)))
    }
}
