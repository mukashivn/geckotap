package com.android

import android.graphics.Bitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.platform.app.InstrumentationRegistry
import com.android.ui.theme.AndroidTheme
import org.junit.Rule
import org.junit.Test

class OnboardingNetworkTest {
    @get:Rule val compose = createComposeRule()

    @Test fun showsMainnet() = checkNetwork(Network.MAINNET, "Mainnet")

    @Test fun showsDevnet() = checkNetwork(Network.DEVNET, "Devnet")

    private fun checkNetwork(network: Network, label: String) {
        compose.setContent { AndroidTheme { OnboardingScreen(network = network, onDone = {}) } }
        compose.onNodeWithText(label).assertIsDisplayed()
        compose.onNodeWithText(if (network == Network.MAINNET) "Devnet" else "Mainnet").assertDoesNotExist()
        compose.onNodeWithText("Get started").assertIsDisplayed()
        for (tab in listOf("Receive", "History", "Scan", "Settings", "Wallet", "Connect wallet")) {
            compose.onNodeWithText(tab).assertDoesNotExist()
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (InstrumentationRegistry.getArguments().getString("captureW01") == "true") {
            val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            instrumentation.targetContext.openFileOutput("W01_${label.lowercase()}.png", 0).use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        }
    }
}
