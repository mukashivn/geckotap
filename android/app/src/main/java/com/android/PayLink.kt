package com.android

/** Pure payer-side link validation (paste, QR and external intents converge here; no Android types, unit tested). */
object PayLink {
    sealed interface Result {
        data class Valid(val request: SolanaPay.TransferRequest) : Result
        data class Invalid(val code: String, val message: String) : Result
    }

    enum class Source { PASTE, CAMERA, INTENT }

    /** Maps link and resolve failures to designed bottom sheets (W25–W2A). */
    enum class ErrorSheetKind { UNSUPPORTED_QR, WRONG_NETWORK, EXPIRED, NO_LONGER_OPEN, OFFLINE, TERMS_MISMATCH }

    data class LinkError(
        val kind: ErrorSheetKind,
        val code: String,
        val message: String,
        val rawInput: String? = null,
    )

    fun classifyError(code: String, message: String, rawInput: String? = null): LinkError {
        val kind = when (code) {
            "WRONG_NETWORK" -> ErrorSheetKind.WRONG_NETWORK
            "INVOICE_EXPIRED", "EXPIRED" -> ErrorSheetKind.EXPIRED
            "INVOICE_NOT_OPEN", "NO_LONGER_OPEN" -> ErrorSheetKind.NO_LONGER_OPEN
            "OFFLINE" -> ErrorSheetKind.OFFLINE
            "TERMS_MISMATCH" -> ErrorSheetKind.TERMS_MISMATCH
            else -> ErrorSheetKind.UNSUPPORTED_QR
        }
        return LinkError(kind, code, message, rawInput)
    }

    /** Single entry for every input source: same strict validation, no source-specific leniency. */
    @Suppress("UNUSED_PARAMETER")
    fun fromInput(source: Source, text: String?, network: Network): Result = parse(text.orEmpty(), network)

    /** Strict parse for [network] plus the product amount range (min 0.01 USDC, sanity max). Never rounds, never guesses. */
    fun parse(text: String, network: Network): Result {
        val s = text.trim()
        if (s.isEmpty()) return Result.Invalid("EMPTY", "Paste a Solana Pay link.")
        val req = try {
            SolanaPay.parse(s, if (network == Network.MAINNET) SolanaPay.Network.MAINNET else SolanaPay.Network.DEVNET)
        } catch (e: SolanaPay.SolanaPayException) {
            // USDC of the other network is a network mismatch (actionable), any other mint is just not USDC.
            val other = if (network == Network.MAINNET) SolanaPay.Network.DEVNET else SolanaPay.Network.MAINNET
            val otherMint = SolanaPay.USDC.getValue(other).mint
            val code = if (e.code == "MINT_NOT_ALLOWED" && e.message.orEmpty().contains(otherMint)) "WRONG_NETWORK" else e.code
            return Result.Invalid(code, message(code, network))
        }
        if (req.amountAtomic < ReceiveModel.MIN_ATOMIC || req.amountAtomic > ReceiveModel.MAX_ATOMIC) {
            return Result.Invalid("AMOUNT_OUT_OF_RANGE", "The amount must be at least 0.01 USDC.")
        }
        return Result.Valid(req)
    }

    fun message(code: String, network: Network): String = when (code) {
        "NOT_SOLANA_URL" -> "This is not a Solana Pay link."
        "TRANSACTION_REQUEST_UNSUPPORTED" -> "Transaction-request links are not supported."
        "BAD_RECIPIENT" -> "The merchant address in this link is not valid."
        "BAD_AMOUNT" -> "The amount in this link is not valid. USDC has at most 6 decimals."
        "MISSING_AMOUNT" -> "This link has no amount."
        "MISSING_SPL_TOKEN", "MINT_NOT_ALLOWED" ->
            "This link is not a USDC payment on ${if (network == Network.MAINNET) "Mainnet" else "Devnet"}."
        "WRONG_NETWORK" -> {
            val current = if (network == Network.MAINNET) "Mainnet" else "Devnet"
            val other = if (network == Network.MAINNET) "Devnet" else "Mainnet"
            "This payment is for $other, but GeckoTap is set to $current. Switch the network in Settings, then scan again."
        }
        "MISSING_REFERENCE", "BAD_REFERENCE", "MULTIPLE_REFERENCES" -> "This link has no valid payment reference."
        "DUPLICATE_PARAM", "UNKNOWN_PARAM", "BAD_ENCODING" -> "This link is malformed."
        else -> "This payment link is not supported."
    }
}
