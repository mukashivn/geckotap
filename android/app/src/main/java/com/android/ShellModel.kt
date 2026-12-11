package com.android

/** Top-level destinations of the notched bottom navigation (Receive · History | [Scan] | Settings · Wallet). */
enum class AppTab { RECEIVE, HISTORY, SCAN, SETTINGS, WALLET }

/** Which action requested wallet connection (used for tailored W02 prompt copy and continuing after connect). */
enum class ConnectReason { RECEIVE, PAY, WALLET }

/** Pure shell rules, unit tested (no Android types). */
object ShellModel {
    val leftTabs = listOf(AppTab.RECEIVE, AppTab.HISTORY)
    val rightTabs = listOf(AppTab.SETTINGS, AppTab.WALLET)

    /** Left to right as drawn; Scan sits in the center notch. */
    val tabs = listOf(AppTab.RECEIVE, AppTab.HISTORY, AppTab.SCAN, AppTab.SETTINGS, AppTab.WALLET)

    /** App opens on the tab used last; first launch (or unknown value) opens Receive. No role, no lock. */
    fun startTab(lastTab: String?): AppTab = AppTab.entries.firstOrNull { it.name == lastTab } ?: AppTab.RECEIVE

    fun label(tab: AppTab): String = when (tab) {
        AppTab.RECEIVE -> "Receive"
        AppTab.HISTORY -> "History"
        AppTab.SCAN -> "Scan"
        AppTab.SETTINGS -> "Settings"
        AppTab.WALLET -> "Wallet"
    }

    /** The bar is always shown on root tabs except while a full-screen flow (Pay, Review, Invoice QR) owns the screen. */
    fun showBottomBar(inFullScreenFlow: Boolean): Boolean = !inFullScreenFlow

    fun shortAddress(address: String): String = if (address.length <= 10) address else "${address.take(4)}…${address.takeLast(4)}"

    enum class ConnectFailureKind { DECLINED, NO_WALLET, CANCELLED, UNREACHABLE }

    /** What the connect-failure bottom sheet shows (W04–W07). [installNeeded] swaps the primary CTA to "Get a wallet". */
    data class ConnectFailure(
        val kind: ConnectFailureKind,
        val title: String,
        val message: String,
        val installNeeded: Boolean = false,
    )

    /**
     * Maps SeekerConnectException / error strings to W04–W07 bottom sheets. Returns null for non-failure messages.
     * Codes come from SeekerConnectException ("Failed: CODE detail").
     */
    fun connectFailure(message: String?): ConnectFailure? {
        if (message == null) return null
        if (message.startsWith("Failed:")) {
            val code = message.removePrefix("Failed:").trim().substringBefore(' ')
            return when (code) {
                "AUTHORIZATION_DECLINED", "REQUEST_DECLINED" -> ConnectFailure(
                    ConnectFailureKind.DECLINED,
                    "Connection declined",
                    "You declined the connection in your wallet. Nothing was shared.",
                )
                "NO_WALLET_FOUND" -> ConnectFailure(
                    ConnectFailureKind.NO_WALLET,
                    "No wallet app found",
                    "Install a Solana wallet such as Phantom or Solflare, then come back and connect.",
                    installNeeded = true,
                )
                "CANCELLED", "SESSION_CLOSED" -> ConnectFailure(
                    ConnectFailureKind.CANCELLED,
                    "Connection cancelled",
                    "The wallet closed before approving. Connect again to continue.",
                )
                else -> ConnectFailure(
                    ConnectFailureKind.UNREACHABLE,
                    "Could not reach your wallet",
                    "Open your wallet app once, then try again. If it keeps failing, restart the wallet app.",
                )
            }
        }
        if (message.startsWith("Error:")) {
            return ConnectFailure(
                ConnectFailureKind.UNREACHABLE,
                "Could not reach your wallet",
                "Open your wallet app once, then try again. If it keeps failing, restart the wallet app.",
            )
        }
        return null
    }

    fun connectFailureMessage(message: String?): String? = connectFailure(message)?.message

    /** Create QR needs a receiving address (either connected wallet or explicit alternate address): no wallet & no alternate means connect first. */
    fun createNeedsConnect(walletConnected: Boolean): Boolean = !walletConnected

    data class ConnectPromptCopy(val title: String, val body: String)

    fun connectPromptCopy(reason: ConnectReason): ConnectPromptCopy = when (reason) {
        ConnectReason.RECEIVE -> ConnectPromptCopy(
            "Connect a wallet to receive",
            "Payments go straight to your own wallet. GeckoTap never holds your money or your keys.",
        )
        ConnectReason.PAY -> ConnectPromptCopy(
            "Connect a wallet to pay",
            "You approve every payment in your wallet. GeckoTap never holds your money or your keys.",
        )
        ConnectReason.WALLET -> ConnectPromptCopy(
            "Connect your Solana wallet",
            "Payments move wallet to wallet. GeckoTap never sees your seed phrase or private keys.",
        )
    }
}
