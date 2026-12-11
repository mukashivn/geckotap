package com.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** T004: durable, device-only journal. Restart = new [PaymentJournal] over the same storage. */
class PaymentJournalTest {
    @get:Rule val tmp = TemporaryFolder()

    private val walletA = "WalletAAAA1111111111111111111111111111111111"
    private val walletB = "WalletBBBB2222222222222222222222222222222222"

    private fun journal(file: File = File(tmp.root, "journal.json")) = PaymentJournal(FileJournalStorage(file))

    private fun invoice(id: String = "inv-1", wallet: String = walletA, network: Network = Network.MAINNET, direction: Direction = Direction.RECEIVED, status: InvoiceStatus = InvoiceStatus.OPEN) =
        JournalInvoice(id, wallet, network, direction, "Merchant1", "USDC", 10_001L, "ref-$id", "Cafe", null, 1_000L, 601_000L, status)

    private fun attempt(id: String = "att-1", state: AttemptState = AttemptState.BUILT, sig: String? = null, wallet: String = walletA, invoiceId: String = "inv-1") =
        JournalAttempt(id, invoiceId, wallet, Network.MAINNET, "SOL", 9, 5_000L, 5_100L, 5_000L, 0L, "bh", 150L, sig, state, 1_000L, 1_000L)

    private fun receipt(sig: String = "sig-1", c: Commitment = Commitment.CONFIRMED, wallet: String = walletA, network: Network = Network.MAINNET, invoiceId: String = "inv-1") =
        JournalReceipt(network, sig, invoiceId, wallet, 42L, 10_001L, c, null, null, null, null, false, false, 2_000L)

    @Test
    fun invoicesSurviveRestartWithExactAtomicAmount() {
        journal().upsertInvoice(invoice())
        val back = journal().invoice(walletA, Network.MAINNET, "inv-1")!!
        assertEquals(10_001L, back.amountAtomic)
        assertEquals(invoice(), back)
    }

    @Test
    fun receiptUpsertIsIdempotentAndUpgradesConfirmedToFinalizedNeverBack() {
        val j = journal()
        j.upsertReceipt(receipt(c = Commitment.CONFIRMED))
        j.upsertReceipt(receipt(c = Commitment.CONFIRMED))
        assertEquals(1, j.receipts(walletA, Network.MAINNET).size)
        j.upsertReceipt(receipt(c = Commitment.FINALIZED))
        assertEquals(Commitment.FINALIZED, journal().receipt(walletA, Network.MAINNET, "sig-1")!!.commitment)
        journal().upsertReceipt(receipt(c = Commitment.CONFIRMED))
        assertEquals(Commitment.FINALIZED, journal().receipt(walletA, Network.MAINNET, "sig-1")!!.commitment)
        assertEquals(1, journal().receipts(walletA, Network.MAINNET).size)
    }

    @Test
    fun receiptKeyIsNetworkAndSignature() {
        val j = journal()
        j.upsertReceipt(receipt(sig = "same", network = Network.MAINNET))
        j.upsertReceipt(receipt(sig = "same", network = Network.DEVNET))
        assertEquals(1, j.receipts(walletA, Network.MAINNET).size)
        assertEquals(1, j.receipts(walletA, Network.DEVNET).size)
    }

    @Test
    fun sameSignatureCannotMoveToAnotherInvoiceOrWallet() {
        val j = journal()
        j.upsertReceipt(receipt())
        try { j.upsertReceipt(receipt(invoiceId = "inv-2")); fail("moved to other invoice") } catch (e: IllegalArgumentException) { /* expected */ }
        try { j.upsertReceipt(receipt(wallet = walletB)); fail("moved to other wallet") } catch (e: IllegalArgumentException) { /* expected */ }
        assertEquals("inv-1", j.receipt(walletA, Network.MAINNET, "sig-1")!!.invoiceId)
    }

    @Test
    fun laterUpsertKeepsKnownFieldsAndStickyFlags() {
        val j = journal()
        j.upsertReceipt(receipt().copy(chainFeeLamports = 5_000L, payer = "PayerX", duplicate = true))
        j.upsertReceipt(receipt(c = Commitment.FINALIZED))
        val r = j.receipt(walletA, Network.MAINNET, "sig-1")!!
        assertEquals(5_000L, r.chainFeeLamports)
        assertEquals("PayerX", r.payer)
        assertTrue(r.duplicate)
        assertNull(r.debitAtomic)

        // Forward enrichment: initial null fee gets filled when refresh delivers non-null fee.
        j.upsertReceipt(receipt(sig = "sig-enrich", c = Commitment.FINALIZED))
        assertNull(j.receipt(walletA, Network.MAINNET, "sig-enrich")!!.chainFeeLamports)
        j.upsertReceipt(receipt(sig = "sig-enrich", c = Commitment.FINALIZED).copy(chainFeeLamports = 5_112L, payer = "PayerY"))
        val enriched = j.receipt(walletA, Network.MAINNET, "sig-enrich")!!
        assertEquals(5_112L, enriched.chainFeeLamports)
        assertEquals("PayerY", enriched.payer)
    }

    @Test
    fun walletsAreSeparated() {
        val j = journal()
        j.upsertInvoice(invoice(wallet = walletA))
        j.upsertInvoice(invoice(id = "inv-b", wallet = walletB))
        j.upsertReceipt(receipt(wallet = walletA))
        j.upsertAttempt(attempt(wallet = walletA))
        assertEquals(listOf("inv-1"), journal().invoices(walletA, Network.MAINNET).map { it.id })
        assertEquals(listOf("inv-b"), journal().invoices(walletB, Network.MAINNET).map { it.id })
        assertNull(journal().invoice(walletB, Network.MAINNET, "inv-1"))
        assertTrue(journal().receipts(walletB, Network.MAINNET).isEmpty())
        assertNull(journal().receipt(walletB, Network.MAINNET, "sig-1"))
        assertTrue(journal().attempts(walletB, Network.MAINNET).isEmpty())
    }

    @Test
    fun networksAreSeparatedAndDirectionFilterWorks() {
        val j = journal()
        j.upsertInvoice(invoice(id = "m", network = Network.MAINNET, direction = Direction.RECEIVED))
        j.upsertInvoice(invoice(id = "d", network = Network.DEVNET, direction = Direction.PAID))
        assertEquals(listOf("m"), j.invoices(walletA, Network.MAINNET).map { it.id })
        assertEquals(listOf("d"), j.invoices(walletA, Network.DEVNET, Direction.PAID).map { it.id })
        assertTrue(j.invoices(walletA, Network.DEVNET, Direction.RECEIVED).isEmpty())
    }

    @Test
    fun invoiceTermsAreImmutableAndStatusOnlyMovesForward() {
        val j = journal()
        j.upsertInvoice(invoice())
        try { j.upsertInvoice(invoice().copy(amountAtomic = 99L)); fail("terms changed") } catch (e: IllegalArgumentException) { /* expected */ }
        j.upsertInvoice(invoice(status = InvoiceStatus.FINALIZED))
        j.upsertInvoice(invoice(status = InvoiceStatus.OPEN))
        assertEquals(InvoiceStatus.FINALIZED, journal().invoice(walletA, Network.MAINNET, "inv-1")!!.status)
    }

    @Test
    fun attemptProgressNeverRegressesAndUnknownSurvivesRestartForResume() {
        val j = journal()
        j.upsertAttempt(attempt(state = AttemptState.BUILT))
        j.upsertAttempt(attempt(state = AttemptState.SUBMITTED, sig = "sig-1"))
        j.upsertAttempt(attempt(state = AttemptState.UNKNOWN))
        try { j.upsertAttempt(attempt(state = AttemptState.BUILT)); fail("regressed") } catch (e: IllegalArgumentException) { /* expected */ }
        val back = journal()
        val a = back.attempts(walletA, Network.MAINNET).single()
        assertEquals(AttemptState.UNKNOWN, a.state)
        assertEquals("sig-1", a.signature)
        assertEquals(listOf("att-1"), back.unresolvedAttempts(walletA, Network.MAINNET).map { it.id })
    }

    @Test
    fun attemptSignatureIsImmutable() {
        val j = journal()
        j.upsertAttempt(attempt(state = AttemptState.SUBMITTED, sig = "sig-1"))
        try { j.upsertAttempt(attempt(state = AttemptState.UNKNOWN, sig = "sig-2")); fail("signature replaced") } catch (e: IllegalArgumentException) { /* expected */ }
    }

    @Test
    fun walletRejectionIsDistinctFromUnknown() {
        val j = journal()
        j.upsertAttempt(attempt(state = AttemptState.SIGNING))
        j.upsertAttempt(attempt(state = AttemptState.REJECTED))
        assertEquals(AttemptState.REJECTED, j.attempts(walletA, Network.MAINNET).single().state)
        assertTrue(j.unresolvedAttempts(walletA, Network.MAINNET).isEmpty())
    }

    @Test
    fun failedWriteLeavesPreviousDurableStateUntouched() {
        val file = File(tmp.root, "journal.json")
        val real = FileJournalStorage(file)
        PaymentJournal(real).upsertInvoice(invoice())
        var failing = false
        val flaky = object : JournalStorage {
            override fun read() = real.read()
            override fun write(text: String) { if (failing) throw java.io.IOException("disk full") else real.write(text) }
        }
        val j = PaymentJournal(flaky)
        failing = true
        try { j.upsertReceipt(receipt()); fail("write succeeded") } catch (e: java.io.IOException) { /* expected */ }
        assertTrue("failed upsert must not appear", j.receipts(walletA, Network.MAINNET).isEmpty())
        assertTrue(PaymentJournal(real).receipts(walletA, Network.MAINNET).isEmpty())
        assertEquals(1, PaymentJournal(real).invoices(walletA, Network.MAINNET).size)
    }

    @Test
    fun leftoverTempFileFromCrashDoesNotCorruptRead() {
        val file = File(tmp.root, "journal.json")
        journal(file).upsertInvoice(invoice())
        File(tmp.root, "journal.json.tmp").writeText("{ half written")
        assertEquals(1, journal(file).invoices(walletA, Network.MAINNET).size)
        journal(file).upsertInvoice(invoice(id = "inv-2")) // next write replaces the stale tmp
        assertEquals(2, journal(file).invoices(walletA, Network.MAINNET).size)
    }

    @Test
    fun corruptDocumentIsNeverOverwritten() {
        val file = File(tmp.root, "journal.json")
        file.writeText("not json")
        val j = journal(file)
        try { j.upsertInvoice(invoice()); fail("overwrote corrupt journal") } catch (e: JournalCorruptException) { /* expected */ }
        assertEquals("not json", file.readText())
    }

    @Test
    fun preferencesDefaultsAndPersistence() {
        val d = journal().preferences()
        assertFalse(d.onboardingDone)
        assertEquals(Network.MAINNET, d.network)
        assertEquals(600, d.defaultExpirySeconds)
        assertTrue(d.usdDisplay)
        assertEquals(StartTab.PAY, d.startTab)
        journal().updatePreferences { it.copy(onboardingDone = true, startTab = StartTab.HISTORY, network = Network.DEVNET, defaultExpirySeconds = 900, usdDisplay = false) }
        val back = journal().preferences()
        assertTrue(back.onboardingDone)
        assertEquals(StartTab.HISTORY, back.startTab)
        assertEquals(Network.DEVNET, back.network)
        assertEquals(900, back.defaultExpirySeconds)
        assertFalse(back.usdDisplay)
    }

    @Test
    fun expiryChangeAffectsFutureInvoicesOnly() {
        val j = journal()
        j.upsertInvoice(invoice())
        j.updatePreferences { it.copy(defaultExpirySeconds = 120) }
        assertEquals(601_000L, journal().invoice(walletA, Network.MAINNET, "inv-1")!!.expiresAtMs)
        try { j.updatePreferences { it.copy(defaultExpirySeconds = 5) }; fail("accepted out-of-range expiry") } catch (e: IllegalArgumentException) { /* expected */ }
        assertEquals(120, journal().preferences().defaultExpirySeconds)
    }

    @Test
    fun journalStoresNoSecretsOnlyIdentifiers() {
        val j = journal()
        j.upsertInvoice(invoice()); j.upsertAttempt(attempt()); j.upsertReceipt(receipt())
        val text = File(tmp.root, "journal.json").readText().lowercase()
        for (word in listOf("privatekey", "private_key", "seed", "mnemonic", "secret", "authtoken", "signedtx", "transactionbase64")) {
            assertFalse("journal must not contain $word", text.contains(word))
        }
    }
}
