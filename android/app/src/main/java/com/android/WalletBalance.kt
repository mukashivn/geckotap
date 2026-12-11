package com.android

import kotlinx.coroutines.CancellationException

/** Read-only balance value. RPC failures yield [Unavailable], never invented 0. */
sealed interface BalanceReading {
    data object Loading : BalanceReading
    data class Available(val atomic: Long) : BalanceReading
    data object Unavailable : BalanceReading
}

data class WalletBalances(
    val network: Network,
    val usdc: BalanceReading = BalanceReading.Loading,
    val sol: BalanceReading = BalanceReading.Loading,
    val updatedAtMs: Long? = null,
) {
    val anyUnavailable: Boolean get() = usdc is BalanceReading.Unavailable || sol is BalanceReading.Unavailable
}

/** Minimal credential-free RPC interface for reading wallet USDC + SOL balances. */
interface WalletBalanceRpc {
    suspend fun accountExists(address: String): Boolean
    suspend fun tokenBalance(tokenAccount: String): Long
    suspend fun solBalanceLamports(address: String): Long
}

class PocWalletBalanceRpc(private val client: PocRpcClient) : WalletBalanceRpc {
    override suspend fun accountExists(address: String): Boolean = client.accounts(listOf(address)).firstOrNull() != null
    override suspend fun tokenBalance(tokenAccount: String): Long = client.tokenBalance(tokenAccount)
    override suspend fun solBalanceLamports(address: String): Long = client.solBalanceLamports(address)
}

/** Pure reader and formatter for Wallet tab balances (token amounts only, no fiat USD). */
object WalletBalanceReader {
    suspend fun fetch(
        rpc: WalletBalanceRpc,
        owner: String,
        network: Network,
        nowMs: () -> Long = { System.currentTimeMillis() },
    ): WalletBalances {
        val solNet = if (network == Network.MAINNET) SolanaPay.Network.MAINNET else SolanaPay.Network.DEVNET
        val usdcMint = SolanaPay.USDC.getValue(solNet).mint

        val usdcReading = try {
            val ata = PaymentVerifier.associatedTokenAddress(owner, usdcMint)
            if (!rpc.accountExists(ata)) BalanceReading.Available(0L)
            else BalanceReading.Available(rpc.tokenBalance(ata))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            BalanceReading.Unavailable
        }

        val solReading = try {
            BalanceReading.Available(rpc.solBalanceLamports(owner))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            BalanceReading.Unavailable
        }

        val updated = if (usdcReading is BalanceReading.Available || solReading is BalanceReading.Available) nowMs() else null
        return WalletBalances(network = network, usdc = usdcReading, sol = solReading, updatedAtMs = updated)
    }

    /** Formats USDC atomic units with at least 2 decimal places and full sub-cent precision if non-zero (e.g. `45.00`, `0.010001`). */
    fun formatUsdc(atomic: Long): String = withTwoDecimals(ReviewModel.displayOrZero(atomic, ReceiveModel.DECIMALS))

    /** Formats the exact SOL balance down to one lamport, with at least two decimal places. */
    fun formatSol(lamports: Long): String = withTwoDecimals(ReviewModel.lamportsToSol(lamports))

    private fun withTwoDecimals(value: String): String {
        val dot = value.indexOf('.')
        return when {
            dot < 0 -> "$value.00"
            value.length - dot - 1 == 1 -> "${value}0"
            else -> value
        }
    }

    /** Derives a human wallet name from MWA walletUriBase/hint without inventing one if unknown. */
    fun walletDisplayName(uriOrHint: String?): String {
        val lower = uriOrHint?.lowercase().orEmpty()
        return when {
            "phantom" in lower -> "Phantom"
            "solflare" in lower -> "Solflare"
            "backpack" in lower -> "Backpack"
            "seedvault" in lower || "seeker" in lower -> "Solana wallet"
            else -> "Solana wallet"
        }
    }
}
