package com.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** T008: merchant invoice entry — exact amounts, recipient safety, immutability of existing invoices. */
class ReceiveTest {
    @get:Rule val tmp = TemporaryFolder()

    private val connected = "11111111111111111111111111111112"
    private val alternate = "So11111111111111111111111111111111111111112"

    private fun atomic(text: String): Long = (ReceiveModel.parseAmountInput(text) as ReceiveModel.Amount.Valid).atomic
    private fun invalid(text: String): ReceiveModel.Amount.Reason = (ReceiveModel.parseAmountInput(text) as ReceiveModel.Amount.Invalid).reason

    // --- amount -----------------------------------------------------------------------------------------------------

    @Test fun smallestPrecisionIsKeptAndShownInFull() {
        assertEquals(10_001L, atomic("0.010001"))
        assertEquals("0.010001", ReceiveModel.display(10_001L))
        assertTrue(ReceiveModel.display(10_001L) != "0.01")
    }

    @Test fun roundTripKeepsEveryAtomicUnit() {
        for (a in listOf(10_000L, 10_001L, 123_456L, 1_000_000L, 19_999_999L, 20_000_000L)) {
            assertEquals(a, atomic(ReceiveModel.display(a)))
        }
        assertEquals("0.01", ReceiveModel.display(10_000L))
        assertEquals("20", ReceiveModel.display(20_000_000L))
    }

    @Test fun rangeBoundsAreInclusive() {
        assertEquals(10_000L, atomic("0.01"))
        assertEquals(20_000_000L, atomic("20"))
        assertEquals(ReceiveModel.Amount.Reason.TOO_LOW, invalid("0.009999"))
        assertEquals(ReceiveModel.Amount.Valid(20_000_001L), ReceiveModel.parseAmountInput("20.000001"))
        assertEquals(1_000_000_000_000L, atomic("1000000"))
        assertEquals(ReceiveModel.Amount.Reason.TOO_HIGH, invalid("1000000.000001"))
        assertEquals(ReceiveModel.Amount.Reason.TOO_HIGH, invalid("10000000"))
    }

    @Test fun malformedEntriesAreRejected() {
        assertEquals(ReceiveModel.Amount.Reason.EMPTY, invalid(""))
        assertEquals(ReceiveModel.Amount.Reason.EMPTY, invalid("   "))
        assertEquals(ReceiveModel.Amount.Reason.TOO_MANY_DECIMALS, invalid("0.0100001"))
        for (bad in listOf("0", "-1", "1e1", "1e-2", "abc", "1,5", "1.", ".5", "0x10", "1 0", "+1", "NaN")) {
            assertTrue("accepted $bad", ReceiveModel.parseAmountInput(bad) is ReceiveModel.Amount.Invalid)
        }
    }

    @Test fun surroundingWhitespaceIsTrimmedOnly() {
        assertEquals(1_500_000L, atomic(" 1.5 "))
    }

    // --- recipient --------------------------------------------------------------------------------------------------

    @Test fun defaultRecipientIsConnectedWallet() {
        val r = ReceiveModel.resolveRecipient(connected, null, false) as ReceiveModel.Recipient.Ok
        assertEquals(connected, r.address)
        assertFalse(r.isAlternate)
    }

    @Test fun noConnectedWalletBlocksCreation() {
        assertEquals(ReceiveModel.Recipient.NoWallet, ReceiveModel.resolveRecipient(null, null, false))
    }

    @Test fun invalidAlternateIsRejected() {
        for (bad in listOf("abc", "0OIl", "not-base58!", "1111", alternate + "x")) {
            assertEquals("accepted $bad", ReceiveModel.Recipient.Invalid, ReceiveModel.resolveRecipient(connected, bad, true))
        }
    }

    @Test fun alternateNeedsExplicitConfirmation() {
        assertEquals(ReceiveModel.Recipient.NeedsConfirmation(alternate), ReceiveModel.resolveRecipient(connected, alternate, false))
        val ok = ReceiveModel.resolveRecipient(connected, alternate, true) as ReceiveModel.Recipient.Ok
        assertEquals(alternate, ok.address)
        assertTrue(ok.isAlternate)
    }

    @Test fun alternateEqualToConnectedNeedsNoConfirmation() {
        val r = ReceiveModel.resolveRecipient(connected, connected, false) as ReceiveModel.Recipient.Ok
        assertFalse(r.isAlternate)
    }

    @Test fun blankAlternateMeansDefault() {
        val r = ReceiveModel.resolveRecipient(connected, "  ", false) as ReceiveModel.Recipient.Ok
        assertEquals(connected, r.address)
    }

    // --- request / response -----------------------------------------------------------------------------------------

    @Test fun requestCarriesExactAtomicAndExpiry() {
        val body = ReceiveModel.createRequest(Network.DEVNET, connected, 10_001L, " Cafe ", null, 900)
        assertEquals("devnet", body.getString("network"))
        assertEquals(connected, body.getString("recipient"))
        assertEquals("10001", body.getString("amountAtomic"))
        assertEquals(900, body.getInt("expirySeconds"))
        assertEquals("Cafe", body.getString("label"))
        assertFalse(body.has("memo"))
    }

    @Test fun invoiceResponseBecomesJournalRecord() {
        val j = JSONObject()
            .put("id", "a".repeat(32)).put("network", "devnet").put("reference", alternate).put("recipient", connected)
            .put("mint", SolanaPay.USDC.getValue(SolanaPay.Network.DEVNET).mint).put("amountAtomic", "10001")
            .put("label", JSONObject.NULL).put("memo", JSONObject.NULL)
            .put("createdAt", "2026-12-10T00:00:00.000Z").put("expiresAt", "2026-12-10T00:10:00.000Z").put("status", "OPEN")
            .put("qr", "solana:x")
        val inv = ReceiveModel.toJournalInvoice(j, connected)
        assertEquals(Direction.RECEIVED, inv.direction)
        assertEquals(Network.DEVNET, inv.network)
        assertEquals(10_001L, inv.amountAtomic)
        assertEquals(600_000L, inv.expiresAtMs - inv.createdAtMs)
        assertEquals(InvoiceStatus.OPEN, inv.status)
        assertEquals(connected, inv.wallet)
    }

    @Test fun verifyResponseBecomesReceiptsAndStatus() {
        val resp = JSONObject()
            .put("invoiceId", "inv-1").put("status", "CONFIRMED").put("paid", true)
            .put("receipts", org.json.JSONArray().put(JSONObject()
                .put("signature", "sig1").put("slot", 77).put("amountAtomic", "10001").put("commitment", "confirmed")
                .put("duplicate", false).put("late", false).put("verifiedAt", "2026-12-10T00:01:00.000Z")))
        assertEquals(InvoiceStatus.CONFIRMED, ReceiveModel.statusOf(resp))
        val inv = JournalInvoice("inv-1", connected, Network.DEVNET, Direction.RECEIVED, connected, "USDC", 10_001L, "ref", null, null, 1_000L, 601_000L, InvoiceStatus.OPEN)
        val r = ReceiveModel.toJournalReceipts(resp, inv).single()
        assertEquals("sig1", r.signature)
        assertEquals(10_001L, r.merchantCreditAtomic)
        assertEquals(Commitment.CONFIRMED, r.commitment)
        assertEquals(77L, r.slot)
        assertEquals(null, r.payer)

        val enriched = JSONObject()
            .put("invoiceId", "inv-1").put("status", "FINALIZED").put("paid", true)
            .put("receipts", org.json.JSONArray().put(JSONObject()
                .put("signature", "sig2").put("slot", 88).put("amountAtomic", "10001").put("commitment", "finalized")
                .put("duplicate", false).put("late", false).put("verifiedAt", "2026-12-10T00:02:00.000Z")
                .put("payer", alternate).put("debitAtomic", "10001").put("debitMint", "USDC").put("chainFeeLamports", 5000)))
        val r2 = ReceiveModel.toJournalReceipts(enriched, inv).single()
        assertEquals(alternate, r2.payer)
        assertEquals(10_001L, r2.debitAtomic)
        assertEquals("USDC", r2.debitMint)
        assertEquals(5000L, r2.chainFeeLamports)
    }

    @Test fun unknownStatusIsNotInvented() {
        assertEquals(null, ReceiveModel.statusOf(JSONObject().put("status", "WEIRD")))
        assertTrue(ReceiveModel.isTerminal(InvoiceStatus.FINALIZED))
        assertTrue(ReceiveModel.isTerminal(InvoiceStatus.EXPIRED))
        assertFalse(ReceiveModel.isTerminal(InvoiceStatus.CONFIRMED))
    }

    @Test fun pollingStopsOnlyWhenNothingMoreCanArrive() {
        val exp = 1_000_000L
        val g = ReceiveModel.POLL_GRACE_MS
        assertTrue(ReceiveModel.shouldPoll(InvoiceStatus.OPEN, exp, exp - 1))
        assertTrue(ReceiveModel.shouldPoll(InvoiceStatus.OPEN, exp, exp + g)) // grace: a tx sent before the deadline may still land
        assertFalse(ReceiveModel.shouldPoll(InvoiceStatus.OPEN, exp, exp + g + 1))
        assertFalse(ReceiveModel.shouldPoll(InvoiceStatus.EXPIRED, exp, exp + g + 1))
        assertTrue(ReceiveModel.shouldPoll(InvoiceStatus.PENDING, exp, exp + 10 * g)) // seen on chain: follow through
        assertTrue(ReceiveModel.shouldPoll(InvoiceStatus.CONFIRMED, exp, exp + 10 * g)) // until FINALIZED
        assertFalse(ReceiveModel.shouldPoll(InvoiceStatus.FINALIZED, exp, 0))
    }

    @Test fun needsEnrichmentOnlyWhenFinalizedWithSignatureAndMissingFee() {
        val base = JournalReceipt(
            network = Network.DEVNET, signature = "sig1", invoiceId = "inv-1", wallet = connected,
            slot = 10L, merchantCreditAtomic = 10_000L, commitment = Commitment.FINALIZED,
            payer = null, debitAtomic = null, debitMint = null, chainFeeLamports = null,
            duplicate = false, late = false, verifiedAtMs = 1_000L,
        )
        assertTrue(ReceiveModel.needsEnrichment(base))
        assertFalse(ReceiveModel.needsEnrichment(null))
        assertFalse(ReceiveModel.needsEnrichment(base.copy(commitment = Commitment.CONFIRMED)))
        assertFalse(ReceiveModel.needsEnrichment(base.copy(signature = "")))
        assertFalse(ReceiveModel.needsEnrichment(base.copy(chainFeeLamports = 5_000L)))
    }

    // --- existing invoices vs preferences --------------------------------------------------------------------------

    @Test fun changingPreferencesDoesNotTouchExistingInvoices() {
        val journal = PaymentJournal(FileJournalStorage(File(tmp.root, "journal.json")))
        val inv = JournalInvoice("inv-1", connected, Network.DEVNET, Direction.RECEIVED, connected, "USDC", 10_001L, "ref", null, null, 1_000L, 601_000L, InvoiceStatus.OPEN)
        journal.upsertInvoice(inv)
        assertEquals(600, ReceiveModel.expirySeconds(journal.preferences()))

        journal.updatePreferences { it.copy(defaultExpirySeconds = 3600) }

        assertEquals(inv, journal.invoice(connected, Network.DEVNET, "inv-1"))
        assertEquals(3600, ReceiveModel.expirySeconds(journal.preferences()))
    }
}
