package com.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** T029: Preference defaults (Mainnet, 600 s TTL), persistence, network isolation, and invoice immutability on expiry edits. */
class SettingsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun newJournal(): PaymentJournal = PaymentJournal(FileJournalStorage(File(tmp.root, "journal.json")))

    @Test
    fun freshInstallDefaultsToMainnetAndSixHundredSecondsExpiry() {
        val j = newJournal()
        val prefs = j.preferences()
        assertEquals(Network.MAINNET, prefs.network)
        assertEquals(600, prefs.defaultExpirySeconds)
        assertTrue(prefs.usdDisplay)
        assertEquals("0.5%", SettingsModel.SLIPPAGE_POLICY_LABEL)
        assertEquals("USD", SettingsModel.CURRENCY_LABEL)
    }

    @Test
    fun preferenceChangesPersistAcrossReloadAndDoNotMutateExistingInvoices() {
        val j1 = newJournal()
        val existing = JournalInvoice(
            id = "inv-1",
            wallet = "7RC8rc3AXNVZ45yyyPkoMTbQetBFfsZwNpoPDz8QUvN2",
            network = Network.MAINNET,
            direction = Direction.RECEIVED,
            recipient = "7RC8rc3AXNVZ45yyyPkoMTbQetBFfsZwNpoPDz8QUvN2",
            mint = SolanaPay.USDC.getValue(SolanaPay.Network.MAINNET).mint,
            amountAtomic = 100_000L,
            reference = "BLfsUufPqwHpTP8fkxLXGd8DrAoopAi3BEEQ8G6dubjC",
            label = null,
            memo = null,
            createdAtMs = 100_000L,
            expiresAtMs = 700_000L,
            status = InvoiceStatus.OPEN,
        )
        j1.upsertInvoice(existing)

        SettingsModel.selectNetwork(j1, Network.DEVNET)
        SettingsModel.updateDefaultExpiry(j1, 900)

        val j2 = newJournal()
        assertEquals(Network.DEVNET, j2.preferences().network)
        assertEquals(900, j2.preferences().defaultExpirySeconds)
        assertEquals(900, ReceiveModel.expirySeconds(j2.preferences()))

        // Existing invoice keeps original deadline and network; isolated from Devnet list.
        val kept = j2.invoice(existing.wallet, Network.MAINNET, "inv-1")!!
        assertEquals(700_000L, kept.expiresAtMs)
        assertTrue(j2.invoices(existing.wallet, Network.DEVNET).isEmpty())
    }

    @Test
    fun expiryFormattingHandlesPresets() {
        assertEquals("10 min", SettingsModel.formatExpiry(600))
        assertEquals("30 min", SettingsModel.formatExpiry(1800))
        assertEquals("90 s", SettingsModel.formatExpiry(90))
    }
}
