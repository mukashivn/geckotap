package com.android

import com.solanamobile.seekerconnect.SeekerConnectPresenter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** T038 (T024c): app shell rules (5-item notched order, start tab, lazy connect, W02-W07 sheets). */
class ShellModelTest {
    @Test
    fun tabsAreInDesignOrderWithScanCenteredAndWalletAdded() {
        assertEquals(listOf(AppTab.RECEIVE, AppTab.HISTORY), ShellModel.leftTabs)
        assertEquals(listOf(AppTab.SETTINGS, AppTab.WALLET), ShellModel.rightTabs)
        assertEquals(
            listOf(AppTab.RECEIVE, AppTab.HISTORY, AppTab.SCAN, AppTab.SETTINGS, AppTab.WALLET),
            ShellModel.tabs,
        )
        assertEquals(
            listOf("Receive", "History", "Scan", "Settings", "Wallet"),
            ShellModel.tabs.map(ShellModel::label),
        )
    }

    @Test
    fun appOpensOnLastUsedTabAndFirstLaunchOpensReceive() {
        assertEquals(AppTab.RECEIVE, ShellModel.startTab(null))
        assertEquals(AppTab.RECEIVE, ShellModel.startTab("NOPE"))
        AppTab.entries.forEach { assertEquals(it, ShellModel.startTab(it.name)) }
    }

    @Test
    fun bottomBarVisibleWithoutWalletAndHiddenOnlyInFullScreenFlow() {
        assertTrue(ShellModel.showBottomBar(inFullScreenFlow = false))
        assertFalse(ShellModel.showBottomBar(inFullScreenFlow = true))
    }

    @Test
    fun createQrAsksForWalletOnlyWhenNoneConnected() {
        assertTrue(ShellModel.createNeedsConnect(walletConnected = false))
        assertFalse(ShellModel.createNeedsConnect(walletConnected = true))
    }

    @Test
    fun connectFailureSheetsMatchW04ThroughW07() {
        assertNull(ShellModel.connectFailure("Network: devnet"))

        val declined = ShellModel.connectFailure("Failed: AUTHORIZATION_DECLINED x")!!
        assertEquals(ShellModel.ConnectFailureKind.DECLINED, declined.kind)
        assertEquals("Connection declined", declined.title)
        assertFalse(declined.installNeeded)
        assertEquals(declined.message, ShellModel.connectFailure("Failed: REQUEST_DECLINED ")!!.message)

        val none = ShellModel.connectFailure("Failed: NO_WALLET_FOUND ")!!
        assertEquals(ShellModel.ConnectFailureKind.NO_WALLET, none.kind)
        assertEquals("No wallet app found", none.title)
        assertTrue(none.installNeeded)

        val cancelled = ShellModel.connectFailure("Failed: CANCELLED ")!!
        assertEquals(ShellModel.ConnectFailureKind.CANCELLED, cancelled.kind)
        assertEquals("Connection cancelled", cancelled.title)
        assertFalse(cancelled.installNeeded)
        assertEquals(cancelled, ShellModel.connectFailure("Failed: SESSION_CLOSED "))

        val unreachable = ShellModel.connectFailure("Failed: ASSOCIATION_FAILED ")!!
        assertEquals(ShellModel.ConnectFailureKind.UNREACHABLE, unreachable.kind)
        assertEquals("Could not reach your wallet", unreachable.title)
        assertEquals(unreachable, ShellModel.connectFailure("Error: IOException: x"))
    }

    @Test
    fun connectPromptCopyMatchesReason() {
        assertEquals("Connect a wallet to receive", ShellModel.connectPromptCopy(ConnectReason.RECEIVE).title)
        assertEquals("Connect a wallet to pay", ShellModel.connectPromptCopy(ConnectReason.PAY).title)
        assertEquals("Connect your Solana wallet", ShellModel.connectPromptCopy(ConnectReason.WALLET).title)
    }

    @Test
    fun addressIsShortenedOnlyWhenLong() {
        assertEquals("G34J…nB2y", ShellModel.shortAddress("G34J3XHNpqZ2LFckMK4KTbSkguYVRf9rGoCDz27ynB2y"))
        assertEquals("abc", ShellModel.shortAddress("abc"))
    }

    @Test
    fun seekerConnectPresenterIsDisabledInFavorOfAppSheets() {
        assertSame(SeekerConnectPresenter.None, MainViewModel.seekerPresenter())
    }
}
