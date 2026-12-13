package com.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Feature 002. Vectors are shared with worker/test/fiat.test.mjs (exact rational, half-up). */
class FiatPricingTest {
    private val vectors = listOf(
        Triple(55000L to 0, "26081.67954248384", 2108760L),
        Triple(1000L to 2, "0.9998411682641529", 10001589L),
        Triple(250000L to 0, "18404.52631276398", 13583615L),
        Triple(1L to 0, "26081.67954248384", 38L),
        Triple(500L to 0, "161.35943831897134", 3098672L),
        Triple(2000L to 0, "1325.1094971238472", 1509309L),
        Triple(1999L to 2, "1.296194090537648", 15422073L),
        Triple(5L to 2, "2", 25000L),
        Triple(1L to 0, "2000000", 1L),
    )

    @Test fun conversionMatchesSharedVectors() {
        for ((md, rate, want) in vectors) assertEquals("$md $rate", want, FiatPricing.toAtomic(md.first, md.second, rate))
    }

    @Test fun badRateIsNull() {
        for (r in listOf("", "0", "-1", "abc", "1.2.3")) assertNull(r, FiatPricing.toAtomic(1, 0, r))
        assertEquals(15L.toBigInteger() to 4, FiatPricing.parseDecimal("1.5e-3"))
    }

    @Test fun parseMinorFollowsCurrencyDecimals() {
        val vnd = FiatPricing.Currency.VND
        val eur = FiatPricing.Currency.EUR
        assertEquals(55000L, FiatPricing.parseMinor("55000", vnd))
        assertNull(FiatPricing.parseMinor("55000.5", vnd))
        assertEquals(1999L, FiatPricing.parseMinor("19.99", eur))
        assertEquals(1990L, FiatPricing.parseMinor("19.9", eur))
        assertNull(FiatPricing.parseMinor("19.999", eur))
        assertNull(FiatPricing.parseMinor("0", vnd))
        assertNull(FiatPricing.parseMinor("", vnd))
        assertNull(FiatPricing.parseMinor("1234567890123", vnd))
    }

    @Test fun keypadRespectsDecimals() {
        val vnd = FiatPricing.Currency.VND
        assertEquals("55", "5".let { FiatPricing.press(it, ".", vnd) }.let { FiatPricing.press(it, "5", vnd) })
        assertEquals("55000", FiatPricing.press("55", "000", vnd))
        assertEquals("0.", FiatPricing.press("", ".", FiatPricing.Currency.USD))
        assertEquals("1.99", FiatPricing.press("1.99", "9", FiatPricing.Currency.USD))
        assertEquals("123456789012", FiatPricing.press("123456789012", "1", vnd))
        assertEquals("55,000", FiatPricing.displayInput("55000"))
        assertEquals("1,234.5", FiatPricing.displayInput("1234.5"))
    }

    @Test fun formatting() {
        assertEquals("55,000 VND", FiatPricing.formatWithCode(55000, FiatPricing.Currency.VND))
        assertEquals("0.05 USD", FiatPricing.formatWithCode(5, FiatPricing.Currency.USD))
        assertEquals("1,234,567.89 EUR", FiatPricing.formatWithCode(123456789, FiatPricing.Currency.EUR))
        assertEquals("26,081.68", FiatPricing.formatRate("26081.67954248384"))
        assertEquals("0.9998", FiatPricing.formatRate("0.9998411682641529"))
        assertEquals("161.36", FiatPricing.formatRate("161.35943831897134"))
        assertEquals("2", FiatPricing.formatRate("2"))
    }

    @Test fun fiatAmountLimitsUseUsdc() {
        val q = FiatPricing.Quote(FiatPricing.Currency.VND, "26081.67954248384", 0, false)
        assertEquals(ReceiveModel.FiatAmount.Valid(55000, 2108760), ReceiveModel.fiatAmount("55000", q, Network.DEVNET))
        // No per-network cap: 55,000 VND (~2.1 USDC) is valid on mainnet too.
        assertEquals(ReceiveModel.FiatAmount.Valid(55000, 2108760), ReceiveModel.fiatAmount("55000", q, Network.MAINNET))
        assertEquals(ReceiveModel.Amount.Reason.TOO_LOW, (ReceiveModel.fiatAmount("100", q, Network.DEVNET) as ReceiveModel.FiatAmount.Invalid).reason)
        assertTrue(ReceiveModel.fiatAmount("600000", q, Network.DEVNET) is ReceiveModel.FiatAmount.Valid)
        // Only the 1,000,000 USDC sanity bound remains (~26.08 billion VND).
        assertEquals(ReceiveModel.Amount.Reason.TOO_HIGH, (ReceiveModel.fiatAmount("999999999999", q, Network.MAINNET) as ReceiveModel.FiatAmount.Invalid).reason)
        // Shown limits are inside the USDC range
        assertEquals("261 VND", ReceiveModel.fiatLimit(ReceiveModel.MIN_ATOMIC, q, roundUp = true))
        assertEquals("26,081 VND", ReceiveModel.fiatLimit(1_000_000, q, roundUp = false))
        assertTrue(FiatPricing.toAtomic(261, 0, q.rate)!! >= ReceiveModel.MIN_ATOMIC)
        assertTrue(FiatPricing.toAtomic(26081, 0, q.rate)!! <= 1_000_000)
    }

    @Test fun quoteAgeAndParse() {
        val o = JSONObject().put("currency", "VND").put("decimals", 0).put("rate", "26081.5").put("observedAt", "2026-12-12T01:53:42Z").put("stale", false)
        val q = FiatPricing.parseQuote(o, FiatPricing.Currency.VND)
        assertTrue(q.usable(q.observedAtMs + FiatPricing.MAX_RATE_AGE_MS))
        assertTrue(!q.usable(q.observedAtMs + FiatPricing.MAX_RATE_AGE_MS + 1))
        assertTrue(runCatching { FiatPricing.parseQuote(o, FiatPricing.Currency.EUR) }.isFailure)
    }

    @Test fun invoiceViewFiatIsOptionalAndStrict() {
        assertNull(FiatPricing.fromInvoiceView(JSONObject().put("fiat", JSONObject.NULL)))
        assertNull(FiatPricing.fromInvoiceView(JSONObject()))
        val f = JSONObject().put("currency", "VND").put("decimals", 0).put("amountMinor", "55000").put("rate", "26081.67954248384").put("observedAt", "2026-12-12T01:53:42Z")
        assertEquals(JournalFiat("VND", 55000, "26081.67954248384", 1797040422000), FiatPricing.fromInvoiceView(JSONObject().put("fiat", f)))
        assertNull(FiatPricing.fromInvoiceView(JSONObject().put("fiat", JSONObject(f.toString()).put("decimals", 2))))
        assertNull(FiatPricing.fromInvoiceView(JSONObject().put("fiat", JSONObject(f.toString()).put("currency", "XYZ"))))
    }

    @Test fun journalKeepsFiatAndOldDocumentsDecode() {
        val store = object : JournalStorage { var t: String? = null; override fun read() = t; override fun write(text: String) { t = text } }
        val j = PaymentJournal(store)
        val inv = JournalInvoice("i1", "w", Network.DEVNET, Direction.RECEIVED, "r", "m", 2108760, "ref", null, null, 1, 2, InvoiceStatus.OPEN,
            fiat = JournalFiat("VND", 55000, "26081.67954248384", 1797040422000))
        j.upsertInvoice(inv)
        j.upsertInvoice(inv.copy(status = InvoiceStatus.FINALIZED, fiat = null)) // later update without fiat keeps it
        assertEquals(inv.fiat, PaymentJournal(store).invoice("w", Network.DEVNET, "i1")?.fiat)
        j.updatePreferences { it.copy(pricingCurrency = "VND") }
        assertEquals(FiatPricing.Currency.VND, SettingsModel.pricingCurrency(PaymentJournal(store).preferences()))
        // A 1.0 document (no fiat, no pricingCurrency) still decodes with defaults.
        store.t = store.t!!.replace(Regex(",\"fiat\":\\{[^}]*\\}"), "").replace(",\"pricingCurrency\":\"VND\"", "").replace(Regex(",\"entryMode\":\"[A-Z]+\""), "")
        val old = PaymentJournal(store)
        assertNull(old.invoice("w", Network.DEVNET, "i1")?.fiat)
        assertEquals(FiatPricing.Currency.JPY, SettingsModel.pricingCurrency(old.preferences(), "JP"))
        assertEquals(FiatPricing.Currency.USD, SettingsModel.pricingCurrency(old.preferences(), "BR"))
        assertTrue(!SettingsModel.fiatEntry(old.preferences()))
    }

    @Test fun createRequestCarriesFiatOnlyWhenPriced() {
        val plain = ReceiveModel.createRequest(Network.DEVNET, "r", 100000, null, null, 600)
        assertTrue(!plain.has("fiat"))
        val priced = ReceiveModel.createRequest(Network.DEVNET, "r", 2108760, null, null, 600, FiatPricing.Currency.VND to 55000L)
        assertEquals("VND", priced.getJSONObject("fiat").getString("currency"))
        assertEquals("55000", priced.getJSONObject("fiat").getString("amountMinor"))
        assertEquals("2108760", priced.getString("amountAtomic"))
    }

    // Shared with worker/test/fiat.test.mjs REF_VECTORS (USDC atomic -> fiat minor, half-up).
    @Test fun referenceConversionMatchesSharedVectors() {
        val v = listOf(
            listOf(2000000L, 0, "26081.67954248384", 52163L), listOf(1000000L, 2, "0.9998411682641529", 100L),
            listOf(2108760L, 0, "26081.67954248384", 55000L), listOf(250000L, 2, "2", 50L),
            listOf(1L, 0, "500000", 1L), listOf(1L, 0, "26081.67954248384", 0L),
        )
        for (x in v) assertEquals(x.toString(), x[3], FiatPricing.toMinor(x[0] as Long, x[1] as Int, x[2] as String))
        val q = FiatPricing.Quote(FiatPricing.Currency.VND, "26081.67954248384", 1797040422000, false)
        assertEquals(JournalFiat("VND", 52163, "26081.67954248384", 1797040422000, JournalFiat.REFERENCE), FiatPricing.referenceOf(2000000, q, JournalFiat.REFERENCE))
        assertNull(FiatPricing.referenceOf(1, q, JournalFiat.REFERENCE))
    }

    @Test fun referenceKindDisplaysApproximately() {
        val f = JournalFiat("VND", 52163, "26081.67954248384", 1797040422000, JournalFiat.REFERENCE)
        assertEquals("≈ 52,163 VND", FiatPricing.priceText(f))
        assertEquals("55,000 VND", FiatPricing.priceText(f.copy(amountMinor = 55000, kind = JournalFiat.PRICE)))
        val view = JSONObject().put("kind", "reference").put("currency", "VND").put("decimals", 0).put("amountMinor", "52163").put("rate", "26081.67954248384").put("observedAt", "2026-12-12T01:53:42Z")
        assertEquals(f, FiatPricing.fromInvoiceView(JSONObject().put("fiat", view)))
    }

    @Test fun regionDefaultsAndSettingsListAreFiatOnly() {
        assertEquals(FiatPricing.Currency.VND, FiatPricing.Currency.defaultFor("VN"))
        assertEquals(FiatPricing.Currency.EUR, FiatPricing.Currency.defaultFor("de"))
        assertEquals(FiatPricing.Currency.USD, FiatPricing.Currency.defaultFor(null))
        assertEquals(FiatPricing.Currency.USD, FiatPricing.Currency.defaultFor("US"))
        assertTrue(FiatPricing.Currency.USDC !in FiatPricing.Currency.FIATS)
        assertEquals(10, FiatPricing.Currency.FIATS.size)
    }

    @Test fun entryModeIsRememberedAndLegacyFiatPrefMapsToFiat() {
        val store = object : JournalStorage { var t: String? = null; override fun read() = t; override fun write(text: String) { t = text } }
        val j = PaymentJournal(store)
        assertTrue(!SettingsModel.fiatEntry(j.preferences()))
        SettingsModel.updateEntryMode(j, true)
        assertTrue(SettingsModel.fiatEntry(PaymentJournal(store).preferences()))
        // Legacy (early 002) doc: pricingCurrency VND, no entryMode -> FIAT entry; legacy "USDC" -> region default + USDC entry.
        j.updatePreferences { it.copy(pricingCurrency = "VND") }
        store.t = store.t!!.replace(Regex(",\"entryMode\":\"[A-Z]+\""), "")
        assertTrue(SettingsModel.fiatEntry(PaymentJournal(store).preferences()))
        store.t = store.t!!.replace("\"pricingCurrency\":\"VND\"", "\"pricingCurrency\":\"USDC\"")
        val p = PaymentJournal(store).preferences()
        assertTrue(!SettingsModel.fiatEntry(p))
        assertEquals(FiatPricing.Currency.KRW, SettingsModel.pricingCurrency(p, "KR"))
    }

    @Test fun journalRoundTripsFiatKind() {
        val store = object : JournalStorage { var t: String? = null; override fun read() = t; override fun write(text: String) { t = text } }
        val j = PaymentJournal(store)
        val f = JournalFiat("EUR", 185, "0.9270237358206429", 1797040422000, JournalFiat.PAYER)
        j.upsertInvoice(JournalInvoice("i2", "w", Network.DEVNET, Direction.PAID, "r", "m", 2000000, "ref", null, null, 1, 2, InvoiceStatus.OPEN, fiat = f))
        assertEquals(f, PaymentJournal(store).invoice("w", Network.DEVNET, "i2")?.fiat)
    }

    @Test fun createRequestCarriesReferenceOnlyForUsdcEntry() {
        val ref = ReceiveModel.createRequest(Network.DEVNET, "r", 2000000, null, null, 600, reference = FiatPricing.Currency.VND)
        assertEquals("VND", ref.getJSONObject("fiatReference").getString("currency"))
        assertTrue(!ref.has("fiat"))
        val priced = ReceiveModel.createRequest(Network.DEVNET, "r", 2108760, null, null, 600, FiatPricing.Currency.VND to 55000L, FiatPricing.Currency.VND)
        assertTrue(!priced.has("fiatReference"))
        assertTrue(!ReceiveModel.createRequest(Network.DEVNET, "r", 1, null, null, 600, reference = FiatPricing.Currency.USDC).has("fiatReference"))
    }
}
