package com.android

/** Pure payer-side link validation (paste, QR and external intents converge here; no Android types, unit tested). */
object PayLink {
    sealed interface Result {
        data class Valid(val request: SolanaPay.TransferRequest) : Result
        data class Invalid(val code: String, val message: String) : Result
    }

    enum class Source { PASTE, CAMERA, INTENT }

    /** Single entry for every input source: same strict validation, no source-specific leniency. */
    @Suppress("UNUSED_PARAMETER")
    fun fromInput(source: Source, text: String?, network: Network): Result = parse(text.orEmpty(), network)

    /** Strict parse for [network] plus the product amount range (0.01 – 20 USDC). Never rounds, never guesses. */
    fun parse(text: String, network: Network): Result {
        val s = text.trim()
        if (s.isEmpty()) return Result.Invalid("EMPTY", "Paste a Solana Pay link.")
        val req = try {
            SolanaPay.parse(s, if (network == Network.MAINNET) SolanaPay.Network.MAINNET else SolanaPay.Network.DEVNET)
        } catch (e: SolanaPay.SolanaPayException) {
            return Result.Invalid(e.code, message(e.code, network))
        }
        if (req.amountAtomic < ReceiveModel.MIN_ATOMIC || req.amountAtomic > ReceiveModel.MAX_ATOMIC) {
            return Result.Invalid("AMOUNT_OUT_OF_RANGE", "The amount must be between 0.01 and 20 USDC.")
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
        "MISSING_REFERENCE", "BAD_REFERENCE", "MULTIPLE_REFERENCES" -> "This link has no valid payment reference."
        "DUPLICATE_PARAM", "UNKNOWN_PARAM", "BAD_ENCODING" -> "This link is malformed."
        else -> "This payment link is not supported."
    }
}
