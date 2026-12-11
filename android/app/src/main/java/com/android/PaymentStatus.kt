package com.android

import com.solanamobile.seekerconnect.SeekerConnectException
import java.io.IOException

/** Every payer-facing failure or waiting state (FR-016). Pure: no Android types, unit tested. */
enum class FailureKind {
    WALLET_REJECTED,
    WALLET_UNAVAILABLE,

    /** The wallet closed (or never completed the handoff) before returning a signature. Nothing was sent. */
    WALLET_CLOSED,

    /** The wallet stayed open without answering within the app's limit. Nothing was sent. */
    WALLET_NO_RESPONSE,
    QUOTE_EXPIRED,
    REQUEST_CLOSED,
    INSUFFICIENT_FUNDS,
    UNSUPPORTED_QR,
    WRONG_NETWORK,
    OFFLINE,
    ROUTE_UNAVAILABLE,

    /** Send outcome ambiguous (FR-017): do not pay again, keep checking, never resend. */
    UNKNOWN_STATUS,

    /** Landed on chain, the server check is still pending: do not pay again. */
    VERIFY_PENDING,

    /** The server could not match a possibly sent payment to the request: do not pay again. */
    VERIFY_REJECTED,
    FEE_CHANGED,

    /** The signed transaction can no longer land and was not sent. */
    SIGNATURE_EXPIRED,
    TX_MISMATCH,
    FAILED_ONCHAIN,
    CHECK_UNAVAILABLE,
    SERVER_UNAVAILABLE,
    GENERIC,
}

enum class StatusAction(val label: String) {
    REVIEW_AGAIN("Review again"),
    TRY_AGAIN("Try again"),
    SCAN_AGAIN("Scan again"),

    /** Read-only lookup of an already signed payment. */
    CHECK_AGAIN("Check again"),
    /** Leaves the payment; shown as "Cancel" (or "Close (keeps checking)" when a payment may be on the network). */
    CLOSE("Cancel"),
}

/** What the status screen shows. [doNotPayAgain] states are never given a retry/review action: a second payment could double charge. */
data class StatusView(
    val kind: FailureKind,
    val title: String,
    val message: String,
    val actions: List<StatusAction>,
    val doNotPayAgain: Boolean,
)

object PaymentStatus {
    /** Kinds where a payment may already be on the network: only a read-only lookup is offered. */
    val DO_NOT_PAY_AGAIN = setOf(FailureKind.UNKNOWN_STATUS, FailureKind.VERIFY_PENDING, FailureKind.VERIFY_REJECTED)

    /**
     * Maps what went wrong BEFORE the payment was sent. Post-send states are chosen explicitly by the flow
     * (UNKNOWN_STATUS, VERIFY_PENDING, FAILED_ONCHAIN, ...), never inferred from an exception.
     */
    fun classify(e: Throwable): FailureKind = when {
        e is WalletTimeoutException -> FailureKind.WALLET_NO_RESPONSE
        e is SeekerConnectException -> when (e.code) {
            SeekerConnectException.Code.REQUEST_DECLINED, SeekerConnectException.Code.CANCELLED,
            SeekerConnectException.Code.AUTHORIZATION_DECLINED -> FailureKind.WALLET_REJECTED
            SeekerConnectException.Code.SESSION_CLOSED, SeekerConnectException.Code.ASSOCIATION_FAILED -> FailureKind.WALLET_CLOSED
            else -> FailureKind.WALLET_UNAVAILABLE
        }
        e is PaymentVerifier.FeeChangedException -> FailureKind.FEE_CHANGED
        e is PaymentVerifier.VerificationException -> FailureKind.TX_MISMATCH
        e is BlockhashExpiredException -> FailureKind.SIGNATURE_EXPIRED
        e is SimulationUnavailableException -> if (causedByNetwork(e)) FailureKind.OFFLINE else FailureKind.CHECK_UNAVAILABLE
        e is PocHttp.HttpException -> classifyHttp(e)
        isInsufficientFunds(e.message) -> FailureKind.INSUFFICIENT_FUNDS
        causedByNetwork(e) -> FailureKind.OFFLINE
        else -> FailureKind.GENERIC
    }

    private fun classifyHttp(e: PocHttp.HttpException): FailureKind {
        val b = e.body
        return when {
            e.status == 409 && b.contains("INVOICE_EXPIRED") -> FailureKind.QUOTE_EXPIRED
            e.status == 409 && b.contains("INVOICE_NOT_OPEN") -> FailureKind.REQUEST_CLOSED
            e.status == 409 && b.contains("TERMS_MISMATCH") -> FailureKind.UNSUPPORTED_QR
            e.status == 400 -> FailureKind.UNSUPPORTED_QR
            e.status == 403 -> FailureKind.WRONG_NETWORK
            e.status == 422 && (b.contains("INSUFFICIENT_SOL") || b.contains("INSUFFICIENT_INPUT_TOKEN") || isInsufficientFunds(b)) -> FailureKind.INSUFFICIENT_FUNDS
            e.status in setOf(422, 502, 504) && ROUTE_CODES.any { b.contains(it) } -> FailureKind.ROUTE_UNAVAILABLE
            else -> FailureKind.SERVER_UNAVAILABLE
        }
    }

    private val ROUTE_CODES = listOf("SWAP_DISABLED", "SWAP_MAINNET_ONLY", "INPUT_NOT_ALLOWED", "JUPITER_", "ALT_NOT_FOUND", "QUOTE_", "SWAP_ROUTE_NOT_ALLOWED", "SIMULATED_DELTA_MISMATCH")

    /** A simulation error that says funds are short (SPL token error 1 = InsufficientFunds, or the runtime's own wording). */
    private fun isInsufficientFunds(text: String?): Boolean =
        text != null && (text.contains("insufficient", ignoreCase = true) || Regex("\"Custom\"\\s*:\\s*1\\b").containsMatchIn(text))

    private fun causedByNetwork(e: Throwable): Boolean {
        var t: Throwable? = e
        var depth = 0
        while (t != null && depth < 6) {
            if (t is IOException) return true
            t = t.cause
            depth++
        }
        return false
    }

    /** Message for an invoice the Worker reports in a state other than OPEN; null when the request is still open. */
    fun requestClosedMessage(status: String): String? = when (status) {
        "OPEN" -> null
        "EXPIRED" -> "This payment request has expired. Nothing was sent. Ask the merchant for a new request."
        else -> "This payment request is no longer open. Ask the merchant for a new request."
    }

    /** Link-level classification used by scan, paste and intents. */
    fun linkFailure(code: String): FailureKind = when (code) {
        "WRONG_NETWORK" -> FailureKind.WRONG_NETWORK
        else -> FailureKind.UNSUPPORTED_QR
    }

    /**
     * Builds the screen for [kind]. [canReview] = the request is still open so a new review makes sense.
     * [detail] carries a specific sentence where the kind alone is not enough (fee amount, unsupported-link reason).
     */
    fun view(kind: FailureKind, canReview: Boolean, network: Network, detail: String? = null): StatusView {
        val retry = if (canReview) listOf(StatusAction.REVIEW_AGAIN) else emptyList()
        val tryAgain = if (canReview) listOf(StatusAction.TRY_AGAIN) else emptyList()
        val close = listOf(StatusAction.CLOSE)
        val other = if (network == Network.MAINNET) "Devnet" else "Mainnet"
        val current = if (network == Network.MAINNET) "Mainnet" else "Devnet"
        fun v(title: String, message: String, actions: List<StatusAction>) = StatusView(kind, title, message, actions, kind in DO_NOT_PAY_AGAIN)
        return when (kind) {
            FailureKind.WALLET_REJECTED -> v("Wallet declined", "You declined the request in your wallet. Nothing was sent and you were not charged.", retry + close)
            FailureKind.WALLET_UNAVAILABLE -> v("Wallet not available", "GeckoTap could not reach your wallet. Nothing was sent.", retry + close)
            FailureKind.WALLET_CLOSED -> v(
                "Wallet closed before signing", "Your wallet closed before GeckoTap received the signature. Nothing was sent and you were not charged. Review again to retry.",
                retry + close,
            )
            FailureKind.WALLET_NO_RESPONSE -> v(
                "Wallet did not respond", "Your wallet did not answer in time. Nothing was sent and you were not charged. Close the wallet app, then review again.",
                retry + close,
            )
            FailureKind.QUOTE_EXPIRED -> if (canReview) v("Quote expired", "Nothing was sent. Refresh the quote and review again.", retry + close)
                else v("Request expired", "This payment request has expired. Nothing was sent. Ask the merchant for a new request.", listOf(StatusAction.SCAN_AGAIN) + close)
            FailureKind.REQUEST_CLOSED -> v("Request closed", "This payment request is no longer open. Ask the merchant for a new request.", listOf(StatusAction.SCAN_AGAIN) + close)
            FailureKind.INSUFFICIENT_FUNDS -> v(
                "Not enough funds", "Your balance is too low for this payment plus network fees. Nothing was sent. Add funds, then review again.", retry + close,
            )
            FailureKind.UNSUPPORTED_QR -> v("Unsupported payment link", detail ?: "This payment link is not supported by GeckoTap.", listOf(StatusAction.SCAN_AGAIN) + close)
            FailureKind.WRONG_NETWORK -> v(
                "Wrong network", detail ?: "This payment is for $other, but GeckoTap is set to $current. Switch the network, then scan again.",
                listOf(StatusAction.SCAN_AGAIN) + close,
            )
            FailureKind.OFFLINE -> v("No connection", "GeckoTap could not reach the network. Check your connection and try again. Nothing was sent.", tryAgain + close)
            FailureKind.ROUTE_UNAVAILABLE -> v(
                "Payment route unavailable", "No route is available to pay with this token right now. Nothing was sent. Pay with USDC or try again later.", tryAgain + close,
            )
            FailureKind.UNKNOWN_STATUS -> v(
                "Checking your payment",
                "We could not confirm whether your payment went through. Do not pay again. GeckoTap keeps checking and will never send it again on its own.",
                listOf(StatusAction.CHECK_AGAIN) + close,
            )
            FailureKind.VERIFY_PENDING -> v(
                "Payment on the network", "Your payment reached the network. The final check is still pending. Do not pay again.",
                listOf(StatusAction.CHECK_AGAIN) + close,
            )
            FailureKind.VERIFY_REJECTED -> v(
                "Payment not matched", "GeckoTap could not match this payment to the request. Do not pay again. Keep the receipt link and contact the merchant.", close,
            )
            FailureKind.FEE_CHANGED -> v("Review the new fee", detail ?: "Your wallet set a different network fee. Nothing was sent. Review again to see and accept it.", retry + close)
            FailureKind.SIGNATURE_EXPIRED -> v("Payment expired", "The payment expired before it reached the network. No funds were spent.", retry + close)
            FailureKind.TX_MISMATCH -> v("Payment blocked", "The payment did not match what you approved, so it was not sent. Nothing was charged.", retry + close)
            FailureKind.FAILED_ONCHAIN -> v("Payment failed", "The payment failed on the network. The merchant was not paid.", close)
            FailureKind.CHECK_UNAVAILABLE -> v("Could not check the payment", "GeckoTap could not check the payment. Nothing was signed. Try again.", tryAgain + close)
            FailureKind.SERVER_UNAVAILABLE -> v("Server unavailable", "The GeckoTap server did not respond. Nothing was sent. Try again.", tryAgain + close)
            FailureKind.GENERIC -> v("Not paid", "The payment was not completed. Nothing was sent.", retry + close)
        }
    }
}
