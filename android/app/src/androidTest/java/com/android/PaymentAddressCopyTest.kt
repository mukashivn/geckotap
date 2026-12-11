package com.android

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.android.ui.theme.AndroidTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class PaymentAddressCopyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val recipient = "7RC8rc3AXNVZ45yyyPkoMTbQetBFfsZwNpoPDz8QUvN2"
    private val payer = "So11111111111111111111111111111111111111112"
    private val mint = SolanaPay.USDC.getValue(SolanaPay.Network.DEVNET).mint
    private val forbidden: () -> Unit = { error("Copy must not approve or navigate") }

    @Test fun reviewCopiesFullExternalRecipient() {
        val request = SolanaPay.TransferRequest(recipient, mint, 500_000L, payer, null, null, null)
        val terms = ReviewModel.Terms(recipient, mint, request.amountAtomic, mint, null, 5_000L, 0L)
        val review = ReviewData(request, "test", true, System.currentTimeMillis() + 60_000, terms, 0, false, false)
        compose.setContent {
            AndroidTheme { ReviewScreen(PayStage.Review(review, null), Network.DEVNET, forbidden, forbidden, forbidden) }
        }
        checkCopy("Copy recipient address", recipient)
        compose.onNodeWithText("Review payment").assertIsDisplayed()
    }

    @Test fun flaggedInvoiceCopiesFullPayerNotSignature() {
        val now = System.currentTimeMillis()
        val receipt = JournalReceipt(Network.DEVNET, "fixture-signature", "test", recipient, null,
            500_000L, Commitment.CONFIRMED, payer, null, null, null, false, true, now)
        val invoice = ActiveInvoice("test", "", 500_000L, recipient, now - 120_000, now - 60_000,
            InvoiceStatus.EXPIRED, Network.DEVNET, listOf(receipt))
        compose.setContent {
            AndroidTheme { InvoiceQrScreen(invoice, forbidden, forbidden, forbidden, forbidden) }
        }
        checkCopy("Copy payer address", payer)
        compose.onNodeWithText("Payment received after expiry").assertExists()
    }

    private fun checkCopy(label: String, expected: String) {
        val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
        val original = compose.runOnIdle { clipboard.primaryClip }
        try {
            compose.runOnIdle { clipboard.setPrimaryClip(ClipData.newPlainText("test", "sentinel")) }
            compose.onNodeWithText(ShellModel.shortAddress(expected), substring = true).assertExists()
            compose.onNodeWithText(label).performScrollTo().performClick()
            compose.runOnIdle { assertEquals(expected, clipboard.primaryClip?.getItemAt(0)?.text?.toString()) }
        } finally {
            compose.runOnIdle {
                if (original != null) clipboard.setPrimaryClip(original)
                else if (android.os.Build.VERSION.SDK_INT >= 28) clipboard.clearPrimaryClip()
            }
        }
    }
}
