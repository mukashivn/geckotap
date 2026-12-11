package com.android

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import java.io.IOException

/** T042: Wallet balance reading (USDC + SOL on active network) must never invent numbers when RPC fails. */
class WalletBalanceTest {
    private val owner = "7RC8rc3AXNVZ45yyyPkoMTbQetBFfsZwNpoPDz8QUvN2"

    @Test
    fun readsExactUsdcAndSolWhenBothSucceed() = runBlocking {
        val rpc = object : WalletBalanceRpc {
            override suspend fun accountExists(address: String) = true
            override suspend fun tokenBalance(tokenAccount: String) = 45_000_000L
            override suspend fun solBalanceLamports(address: String) = 1_203_100_000L
        }
        val b = WalletBalanceReader.fetch(rpc, owner, Network.MAINNET) { 123_456L }
        assertEquals(Network.MAINNET, b.network)
        assertEquals(BalanceReading.Available(45_000_000L), b.usdc)
        assertEquals(BalanceReading.Available(1_203_100_000L), b.sol)
        assertEquals(123_456L, b.updatedAtMs)
        assertFalse(b.anyUnavailable)
        assertEquals("45.00", WalletBalanceReader.formatUsdc(45_000_000L))
        assertEquals("0.010001", WalletBalanceReader.formatUsdc(10_001L))
        assertEquals("1.2031", WalletBalanceReader.formatSol(1_203_100_000L))
    }

    @Test
    fun missingUsdcAtaIsHonestZeroWhenRpcSucceeded() = runBlocking {
        var tokenCalled = false
        val rpc = object : WalletBalanceRpc {
            override suspend fun accountExists(address: String) = false
            override suspend fun tokenBalance(tokenAccount: String): Long {
                tokenCalled = true
                error("should not query missing ATA")
            }
            override suspend fun solBalanceLamports(address: String) = 500_000_000L
        }
        val b = WalletBalanceReader.fetch(rpc, owner, Network.DEVNET)
        assertFalse(tokenCalled)
        assertEquals(BalanceReading.Available(0L), b.usdc)
        assertEquals(BalanceReading.Available(500_000_000L), b.sol)
        assertFalse(b.anyUnavailable)
    }

    @Test
    fun solRpcFailureYieldsUnavailableNotZeroWhileUsdcRemainsAccurate() = runBlocking {
        val rpc = object : WalletBalanceRpc {
            override suspend fun accountExists(address: String) = true
            override suspend fun tokenBalance(tokenAccount: String) = 12_500_000L
            override suspend fun solBalanceLamports(address: String): Long = throw IOException("timeout")
        }
        val b = WalletBalanceReader.fetch(rpc, owner, Network.MAINNET) { 999L }
        assertEquals(BalanceReading.Available(12_500_000L), b.usdc)
        assertEquals(BalanceReading.Unavailable, b.sol)
        assertTrue(b.anyUnavailable)
        assertEquals(999L, b.updatedAtMs)
    }

    @Test
    fun allRpcErrorsYieldBothUnavailableAndNeverInventBalances() = runBlocking {
        val rpc = object : WalletBalanceRpc {
            override suspend fun accountExists(address: String): Boolean = throw RpcException("rpc down")
            override suspend fun tokenBalance(tokenAccount: String): Long = throw RpcException("rpc down")
            override suspend fun solBalanceLamports(address: String): Long = throw RpcException("rpc down")
        }
        val b = WalletBalanceReader.fetch(rpc, owner, Network.DEVNET)
        assertEquals(BalanceReading.Unavailable, b.usdc)
        assertEquals(BalanceReading.Unavailable, b.sol)
        assertTrue(b.anyUnavailable)
        assertNull(b.updatedAtMs)
    }

    @Test
    fun rpcEmptyAccountListShowsUnavailableAndEnablesRetry() = runBlocking {
        val b = WalletBalanceReader.fetch(balanceRpcWithAccounts("[]"), owner, Network.MAINNET)
        assertEquals(BalanceReading.Unavailable, b.usdc)
        assertEquals(BalanceReading.Available(500_000_000L), b.sol)
        assertTrue(b.anyUnavailable)
    }

    @Test
    fun rpcExtraAccountEntriesShowUnavailableAndEnableRetry() = runBlocking {
        val b = WalletBalanceReader.fetch(balanceRpcWithAccounts("[null,null]"), owner, Network.MAINNET)
        assertEquals(BalanceReading.Unavailable, b.usdc)
        assertTrue(b.anyUnavailable)
    }

    @Test
    fun rpcExplicitNullAccountShowsZeroWithoutRetry() = runBlocking {
        val b = WalletBalanceReader.fetch(balanceRpcWithAccounts("[null]"), owner, Network.MAINNET)
        assertEquals(BalanceReading.Available(0L), b.usdc)
        assertFalse(b.anyUnavailable)
    }

    private fun balanceRpcWithAccounts(values: String) = PocWalletBalanceRpc(PocRpcClient { method, _ ->
        when (method) {
            "getMultipleAccounts" -> JSONObject("""{"value":$values}""")
            "getBalance" -> JSONObject().put("value", 500_000_000L)
            else -> throw AssertionError("Unexpected RPC: $method")
        }
    })

    @Test
    fun malformedUsdcAmountsDoNotMaskValidSol() = runBlocking {
        for (raw in listOf("\"-1\"", "\"1.5\"", "\"oops\"", "\"9223372036854775808\"", "1", "null", "\"+1\"")) {
            val b = WalletBalanceReader.fetch(balanceRpcWithAmounts(raw, "2"), owner, Network.MAINNET)
            assertEquals(raw, BalanceReading.Unavailable, b.usdc)
            assertEquals(raw, BalanceReading.Available(2L), b.sol)
            assertTrue(raw, b.anyUnavailable)
        }
    }

    @Test
    fun malformedSolAmountsDoNotMaskValidUsdc() = runBlocking {
        for (raw in listOf("-1", "1.5", "2.0", "9223372036854775808", "\"2\"", "null", "true")) {
            val b = WalletBalanceReader.fetch(balanceRpcWithAmounts("\"1\"", raw), owner, Network.MAINNET)
            assertEquals(raw, BalanceReading.Unavailable, b.sol)
            assertEquals(raw, BalanceReading.Available(1L), b.usdc)
            assertTrue(raw, b.anyUnavailable)
        }
    }

    @Test
    fun exactRpcBalancesPreserveZeroAndLongMax() = runBlocking {
        for (amount in listOf(0L, Long.MAX_VALUE)) {
            val b = WalletBalanceReader.fetch(balanceRpcWithAmounts("\"$amount\"", "$amount"), owner, Network.MAINNET)
            assertEquals(BalanceReading.Available(amount), b.usdc)
            assertEquals(BalanceReading.Available(amount), b.sol)
            assertFalse(b.anyUnavailable)
        }
    }

    private fun balanceRpcWithAmounts(usdc: String, sol: String): WalletBalanceRpc {
        val rpc = PocWalletBalanceRpc(PocRpcClient { method, _ ->
            when (method) {
                "getTokenAccountBalance" -> JSONObject("""{"value":{"amount":$usdc}}""")
                "getBalance" -> JSONObject("""{"value":$sol}""")
                else -> throw AssertionError("Unexpected RPC: $method")
            }
        })
        return object : WalletBalanceRpc by rpc {
            override suspend fun accountExists(address: String) = true
        }
    }

    @Test
    fun nativeSolShowsExactPositiveAmountsAtAndBelowFourDecimalBoundary() {
        assertEquals("0.00", WalletBalanceReader.formatSol(0L))
        assertEquals("0.50", WalletBalanceReader.formatSol(500_000_000L))
        assertEquals("1.00", WalletBalanceReader.formatSol(1_000_000_000L))
        assertEquals("0.000000001", WalletBalanceReader.formatSol(1L))
        assertEquals("0.000099999", WalletBalanceReader.formatSol(99_999L))
        assertEquals("0.0001", WalletBalanceReader.formatSol(100_000L))
        assertEquals("0.000100001", WalletBalanceReader.formatSol(100_001L))
    }

    @Test
    fun formatsIncludeNoFiatCurrencySymbols() {
        val u = WalletBalanceReader.formatUsdc(12_340_000L)
        val s = WalletBalanceReader.formatSol(5_000L)
        assertFalse(u.contains('$'))
        assertFalse(s.contains('$'))
        assertEquals("12.34", u)
        assertEquals("0.00", WalletBalanceReader.formatUsdc(0L))
    }
}
