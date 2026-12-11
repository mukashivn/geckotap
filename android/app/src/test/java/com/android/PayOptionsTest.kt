package com.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PayOptionsTest {

    @Test
    fun missingCostRowNeverLabeledCheapestAndFlagsStayDistinctFromReasons() {
        val raw = JSONObject(
            """
            {
              "market": { "observedAt": "2026-12-10T01:00:00Z", "stale": true, "ageSec": 45 },
              "attribution": { "text": "Price data by CoinGecko", "url": "https://www.coingecko.com" },
              "options": [
                {
                  "mint": "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v",
                  "symbol": "USDC",
                  "decimals": 6,
                  "path": "direct",
                  "eligible": true,
                  "reasons": [],
                  "flags": ["MARKET_STALE", "PRICE_UNKNOWN"],
                  "estimatedInput": "0.100000",
                  "effectiveCostUsd": null,
                  "cheapest": true,
                  "payerBalanceAtomic": "500000"
                },
                {
                  "mint": "So11111111111111111111111111111111111111112",
                  "symbol": "SOL",
                  "decimals": 9,
                  "path": "swap",
                  "eligible": false,
                  "reasons": ["INSUFFICIENT_SOL_FOR_FEES"],
                  "flags": ["LOW_RESERVE", "VOLATILE_24H"],
                  "estimatedInput": "0.001700000",
                  "effectiveCostUsd": "0.105000",
                  "cheapest": true,
                  "payerBalanceAtomic": "2000000"
                }
              ]
            }
            """.trimIndent(),
        )
        val parsed = PayViewModel.parseOptionsResponse(raw)
        assertEquals("Price data by CoinGecko (https://www.coingecko.com)", parsed.attribution)
        assertEquals(45L, parsed.ageSec)
        assertTrue(parsed.stale)

        val usdc = parsed.options[0]
        assertNull(usdc.effectiveCostUsd)
        assertFalse("missing-cost row must never be labeled cheapest", usdc.cheapest)
        assertEquals(listOf("MARKET_STALE", "PRICE_UNKNOWN"), usdc.flags)
        assertTrue(usdc.reasons.isEmpty())

        val sol = parsed.options[1]
        assertFalse("ineligible row must never be labeled cheapest", sol.cheapest)
        assertEquals(listOf("INSUFFICIENT_SOL_FOR_FEES"), sol.reasons)
        assertEquals(listOf("LOW_RESERVE", "VOLATILE_24H"), sol.flags)
    }
}
