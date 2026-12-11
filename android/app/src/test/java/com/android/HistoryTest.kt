package com.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.time.ZoneId

/** T026: History day grouping, two-network separation, empty state, 0.010001 exact precision, and share allowlist. */
class HistoryTest {
    @get:Rule val tmp = TemporaryFolder()

    private val walletA = "G34J3XHNpqZ2LFckMK4KTbSkguYVRf9rGoCDz27ynB2y"
    private val walletB = "7RC8rc3AXNVZ45yyyPkoMTbQetBFfsZwNpoPDz8QUvN2"
    private val utc = ZoneId.of("UTC")

    private fun journal() = PaymentJournal(FileJournalStorage(File(tmp.root, "journal.json")))

    @Test
    fun groupsEntriesByLocalDayInDescendingOrder() {
        val j = journal()
        val now = Instant.parse("2026-12-10T15:00:00Z").toEpochMilli()
        val tToday = Instant.parse("2026-12-10T10:30:00Z").toEpochMilli()
        val tYesterday = Instant.parse("2026-12-09T20:15:00Z").toEpochMilli()
        val tOlder = Instant.parse("2026-12-05T08:00:00Z").toEpochMilli()

        fun seed(id: String, at: Long, amount: Long) {
            j.upsertInvoice(
                JournalInvoice(
                    id = id, wallet = walletA, network = Network.MAINNET, direction = Direction.RECEIVED,
                    recipient = walletA, mint = SolanaPay.USDC.getValue(SolanaPay.Network.MAINNET).mint,
                    amountAtomic = amount, reference = "ref-$id", label = "Private table 4", memo = null,
                    createdAtMs = at - 60_000, expiresAtMs = at + 600_000, status = InvoiceStatus.FINALIZED,
                ),
            )
            j.upsertReceipt(
                JournalReceipt(
                    network = Network.MAINNET, signature = "sig-$id", invoiceId = id, wallet = walletA,
                    slot = 298_412_094L, merchantCreditAtomic = amount, commitment = Commitment.FINALIZED,
                    payer = walletB, debitAtomic = amount, debitMint = SolanaPay.USDC.getValue(SolanaPay.Network.MAINNET).mint,
                    chainFeeLamports = 5_000L, duplicate = false, late = false, verifiedAtMs = at,
                ),
            )
        }

        seed("1", tToday, 12_500_000L)
        seed("2", tYesterday, 45_000_000L)
        seed("3", tOlder, 10_001L)

        val groups = HistoryModel.buildGroups(j, walletA, Network.MAINNET, Direction.RECEIVED, nowMs = now, zone = utc)
        assertEquals(listOf("TODAY", "YESTERDAY", "5 DEC 2026"), groups.map { it.header })
        assertEquals("0.010001", ReviewModel.display(groups[2].entries.single().invoice.amountAtomic))
    }

    @Test
    fun keepsNetworksAndWalletsIsolatedAndHandlesEmptyState() {
        val j = journal()
        j.upsertInvoice(
            JournalInvoice(
                id = "dev-1", wallet = walletA, network = Network.DEVNET, direction = Direction.PAID,
                recipient = walletB, mint = SolanaPay.USDC.getValue(SolanaPay.Network.DEVNET).mint,
                amountAtomic = 100_000L, reference = "ref-dev", label = null, memo = null,
                createdAtMs = 1_000L, expiresAtMs = 601_000L, status = InvoiceStatus.FINALIZED,
            ),
        )
        assertTrue(HistoryModel.buildGroups(j, walletA, Network.MAINNET, Direction.PAID).isEmpty())
        assertTrue(HistoryModel.buildGroups(j, walletB, Network.DEVNET, Direction.PAID).isEmpty())
        assertTrue(HistoryModel.buildGroups(j, walletA, Network.DEVNET, Direction.RECEIVED).isEmpty())
        assertEquals(1, HistoryModel.buildGroups(j, walletA, Network.DEVNET, Direction.PAID).single().entries.size)
    }

    @Test
    fun receiptAndShareAllowlistPreserveSixDecimalsAndExcludePrivateFields() {
        val j = journal()
        val at = Instant.parse("2026-12-10T14:32:18Z").toEpochMilli()
        val invId = "internal-secret-uuid-999"
        val secretNote = "VIP customer table #7 personal phone"
        j.upsertInvoice(
            JournalInvoice(
                id = invId, wallet = walletA, network = Network.MAINNET, direction = Direction.RECEIVED,
                recipient = walletA, mint = SolanaPay.USDC.getValue(SolanaPay.Network.MAINNET).mint,
                amountAtomic = 10_001L, reference = "refPublicKeyXYZ", label = secretNote, memo = "app-note",
                createdAtMs = at - 30_000, expiresAtMs = at + 600_000, status = InvoiceStatus.FINALIZED,
            ),
        )
        j.upsertReceipt(
            JournalReceipt(
                network = Network.MAINNET, signature = "5nK9testSignatureXYZ1234567890", invoiceId = invId, wallet = walletA,
                slot = 298_412_094L, merchantCreditAtomic = 10_001L, commitment = Commitment.FINALIZED,
                payer = walletB, debitAtomic = 84_600_000L, debitMint = "So11111111111111111111111111111111111111112",
                chainFeeLamports = 5_000L, duplicate = false, late = false, verifiedAtMs = at,
            ),
        )

        val entry = HistoryModel.buildGroups(j, walletA, Network.MAINNET, Direction.RECEIVED, nowMs = at, zone = utc)
            .single().entries.single()
        val share = HistoryModel.toShareableReceipt(entry)

        // Exact 0.010001 USDC precision — never rounded to 0.01 USDC
        assertEquals("0.010001 USDC", share.amountUsdcText)
        assertEquals("0.010001 USDC", HistoryModel.exactUsdcText(entry.invoice.amountAtomic))

        val rendered = (listOf(share.amountUsdcText, share.statusLabel) + share.publicRows().map { "${it.first}:${it.second}" } + (share.explorerUrl ?: "")).joinToString("\n")
        assertTrue(rendered.contains("0.010001 USDC"))
        assertTrue(rendered.contains("Network fee:0.000005 SOL"))
        assertTrue(rendered.contains("solscan.io/tx/5nK9testSignatureXYZ1234567890"))
        // Allowlist: never leak internal UUIDs, private receipt labels, or local app notes
        assertFalse(rendered.contains(invId))
        assertFalse(rendered.contains(secretNote))
        assertFalse(rendered.contains("app-note"))
    }

    @Test
    fun shareReceiptOmitsNetworkFeeWhenNullOrWithoutReceipt() {
        val j = journal()
        val at = Instant.parse("2026-12-10T14:32:18Z").toEpochMilli()
        val usdcMint = SolanaPay.USDC.getValue(SolanaPay.Network.DEVNET).mint

        // Finalized invoice with pre-enrichment null fee
        j.upsertInvoice(
            JournalInvoice(
                id = "fin-null-fee", wallet = walletA, network = Network.DEVNET, direction = Direction.RECEIVED,
                recipient = walletA, mint = usdcMint, amountAtomic = 1_000_000L, reference = "refFin", label = null, memo = null,
                createdAtMs = at - 30_000, expiresAtMs = at + 600_000, status = InvoiceStatus.FINALIZED,
            ),
        )
        j.upsertReceipt(
            JournalReceipt(
                network = Network.DEVNET, signature = "sig-no-fee", invoiceId = "fin-null-fee", wallet = walletA,
                slot = 100L, merchantCreditAtomic = 1_000_000L, commitment = Commitment.FINALIZED,
                payer = null, debitAtomic = null, debitMint = null, chainFeeLamports = null,
                duplicate = false, late = false, verifiedAtMs = at,
            ),
        )
        // Expired invoice without any receipt
        j.upsertInvoice(
            JournalInvoice(
                id = "exp-no-rec", wallet = walletA, network = Network.DEVNET, direction = Direction.RECEIVED,
                recipient = walletA, mint = usdcMint, amountAtomic = 2_000_000L, reference = "refExp", label = null, memo = null,
                createdAtMs = at - 700_000, expiresAtMs = at - 100_000, status = InvoiceStatus.EXPIRED,
            ),
        )

        val entries = HistoryModel.buildGroups(j, walletA, Network.DEVNET, Direction.RECEIVED, nowMs = at, zone = utc)
            .flatMap { it.entries }
            .associateBy { it.invoice.id }

        val finShare = HistoryModel.toShareableReceipt(entries.getValue("fin-null-fee"))
        val expShare = HistoryModel.toShareableReceipt(entries.getValue("exp-no-rec"))
        assertFalse(finShare.publicRows().any { it.first == "Network fee" })
        assertFalse(expShare.publicRows().any { it.first == "Network fee" })
    }

    @Test
    fun receiptHeroMapsStatusesAndPrioritizesFlags() {
        assertEquals(
            HistoryModel.ReceiptHero(HistoryModel.HeroKind.FINALIZED, HistoryModel.HeroTone.SUCCESS),
            HistoryModel.receiptHero(HistoryModel.BadgeStatus.FINALIZED, emptyList()),
        )
        assertEquals(
            HistoryModel.ReceiptHero(HistoryModel.HeroKind.CONFIRMED, HistoryModel.HeroTone.SUCCESS),
            HistoryModel.receiptHero(HistoryModel.BadgeStatus.CONFIRMED, emptyList()),
        )
        assertEquals(
            HistoryModel.ReceiptHero(HistoryModel.HeroKind.PENDING, HistoryModel.HeroTone.NEUTRAL),
            HistoryModel.receiptHero(HistoryModel.BadgeStatus.PENDING, emptyList()),
        )
        assertEquals(
            HistoryModel.ReceiptHero(HistoryModel.HeroKind.EXPIRED, HistoryModel.HeroTone.WARN),
            HistoryModel.receiptHero(HistoryModel.BadgeStatus.EXPIRED, emptyList()),
        )
        assertEquals(
            HistoryModel.ReceiptHero(HistoryModel.HeroKind.FAILED, HistoryModel.HeroTone.ERROR),
            HistoryModel.receiptHero(HistoryModel.BadgeStatus.FAILED, emptyList()),
        )
        assertEquals(
            HistoryModel.ReceiptHero(HistoryModel.HeroKind.FLAGGED, HistoryModel.HeroTone.WARN),
            HistoryModel.receiptHero(HistoryModel.BadgeStatus.FINALIZED, listOf(HistoryModel.BadgeStatus.LATE)),
        )
    }

    @Test
    fun paidWithTextFormatsKnownMintsAndShortensUnknown() {
        val devUsdc = SolanaPay.USDC.getValue(SolanaPay.Network.DEVNET).mint
        val wsol = "So11111111111111111111111111111111111111112"
        val bonk = "DezXAZ8z7PnrnRJjz3wXBoRgixCa6xjnB7YaB1pPB263"
        val unknownMint = "9xQeWvG816bUx9EPjHmaT23yvVM2ZWbrrpZb9PusVFin"

        assertEquals("1.5 USDC", HistoryModel.paidWithText(1_500_000L, devUsdc, Network.DEVNET))
        assertEquals("0.012345678 SOL", HistoryModel.paidWithText(12_345_678L, wsol, Network.MAINNET))
        assertEquals("50 BONK", HistoryModel.paidWithText(5_000_000L, bonk, Network.MAINNET))
        assertEquals("1 9xQe…VFin", HistoryModel.paidWithText(1_000_000L, unknownMint, Network.DEVNET))
        assertNull(HistoryModel.paidWithText(null, devUsdc, Network.DEVNET))
        assertNull(HistoryModel.paidWithText(1_500_000L, null, Network.DEVNET))
    }
}
