package com.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PayerCancelledTest {
    private fun inv(status: InvoiceStatus = InvoiceStatus.OPEN, declined: String? = "2026-12-11T08:00:00Z", dismissed: String? = null, local: Boolean = false) =
        ActiveInvoice("inv-1", "solana:x", 120_000, "r", 0, Long.MAX_VALUE, status, Network.MAINNET, cancelledLocally = local, payerDeclinedAt = declined, declineDismissedAt = dismissed)

    @Test
    fun showsOnlyForOpenUndismissedDecline() {
        assertTrue(inv().showPayerCancelled)
        assertFalse(inv(declined = null).showPayerCancelled)
        assertFalse(inv(dismissed = "2026-12-11T08:00:00Z").showPayerCancelled)
        assertTrue("newer decline shows again", inv(dismissed = "2026-12-11T07:00:00Z").showPayerCancelled)
        assertFalse(inv(local = true).showPayerCancelled)
        for (s in listOf(InvoiceStatus.PENDING, InvoiceStatus.CONFIRMED, InvoiceStatus.FINALIZED, InvoiceStatus.EXPIRED)) {
            assertFalse("payment or expiry wins: $s", inv(status = s).showPayerCancelled)
        }
    }

    @Test
    fun cancelLabelOutsideDoNotPayAgain() {
        assertTrue(StatusAction.CLOSE.label == "Cancel")
    }
}
