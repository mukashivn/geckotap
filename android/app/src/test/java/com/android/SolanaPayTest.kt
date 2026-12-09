package com.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/** Runs the shared fixtures (fixtures/solana-pay/cases.json) used by the Worker tests too. */
class SolanaPayTest {
    private val fx = JSONObject(File("../../fixtures/solana-pay/cases.json").readText())

    private fun net(s: String) = if (s == "mainnet") SolanaPay.Network.MAINNET else SolanaPay.Network.DEVNET
    private fun JSONObject.str(k: String): String? = if (isNull(k)) null else getString(k)

    @Test
    fun validCases_parseAndRoundTrip() {
        val cases = fx.getJSONArray("valid")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val e = c.getJSONObject("expect")
            val r = SolanaPay.parse(c.getString("url"), net(c.getString("network")))
            val expected = SolanaPay.TransferRequest(
                e.getString("recipient"), e.getString("mint"), e.getString("amountAtomic").toLong(),
                e.getString("reference"), e.str("label"), e.str("message"), e.str("memo"),
            )
            assertEquals(c.getString("name"), expected, r)
            assertEquals(c.getString("name") + " roundtrip", r, SolanaPay.parse(SolanaPay.encode(r, net(c.getString("network"))), net(c.getString("network"))))
        }
    }

    @Test
    fun invalidCases_rejectWithExpectedCode() {
        val cases = fx.getJSONArray("invalid")
        val failures = mutableListOf<String>()
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            try {
                SolanaPay.parse(c.getString("url"), net(c.getString("network")))
                failures += "${c.getString("name")}: accepted"
            } catch (e: SolanaPay.SolanaPayException) {
                if (e.code != c.getString("error")) failures += "${c.getString("name")}: ${e.code} != ${c.getString("error")}"
            }
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    @Test
    fun formatAmount_canonical() {
        assertEquals("5", SolanaPay.formatAmount(5_000_000, 6))
        assertEquals("0.010001", SolanaPay.formatAmount(10_001, 6))
        assertEquals("12.5", SolanaPay.formatAmount(12_500_000, 6))
    }
}
