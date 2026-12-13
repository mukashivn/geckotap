package com.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.android.ui.theme.AndroidTheme
import com.android.ui.theme.BgPrimary
import com.solanamobile.seekerconnect.compose.SeekerConnectButton

class MainActivity : ComponentActivity() {
    /** Solana Pay link opened from another app; consumed once by the UI, then validated like paste and camera. */
    private var incomingLink by mutableStateOf<String?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == Intent.ACTION_VIEW) incomingLink = intent.dataString ?: ""
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        if (savedInstanceState == null && intent?.action == Intent.ACTION_VIEW) incomingLink = intent.dataString ?: ""

        setContent {
            AndroidTheme {
                val viewModel: MainViewModel = viewModel()
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                val receiveVm: ReceiveViewModel = viewModel()
                val receive by receiveVm.state.collectAsStateWithLifecycle()
                val payVm: PayViewModel = viewModel()
                val pay by payVm.state.collectAsStateWithLifecycle()
                val appPrefs = remember { getSharedPreferences("geckotap_app", MODE_PRIVATE) }
                var onboarded by remember { mutableStateOf(appPrefs.getBoolean("onboarded", false)) }
                var tab by rememberSaveable { mutableStateOf(ShellModel.startTab(appPrefs.getString("last_tab", null))) }
                LaunchedEffect(tab) { appPrefs.edit().putString("last_tab", tab.name).apply() }
                var inPay by rememberSaveable { mutableStateOf(false) }
                var selectedReceiptEntry by remember { mutableStateOf<HistoryModel.HistoryEntry?>(null) }
                var devTools by rememberSaveable { mutableStateOf(false) }
                var scanLinkError by remember { mutableStateOf<PayLink.LinkError?>(null) }
                var connectPromptReason by remember { mutableStateOf<ConnectReason?>(null) }
                val debuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
                val network = if (state.mainnet) Network.MAINNET else Network.DEVNET

                // A payment resumed after a restart or foreground return stays visible.
                LaunchedEffect(pay.stage) { if (pay.stage is PayStage.Working || pay.stage is PayStage.Done || pay.stage is PayStage.Waiting) inPay = true }

                // Resolve failure returns cleanly to Scan to display W27–W2A link error sheets.
                LaunchedEffect(inPay, pay.stage, pay.linkError) {
                    val le = pay.linkError
                    if (inPay && pay.stage is PayStage.Input && le != null) {
                        scanLinkError = le
                        payVm.reset()
                        inPay = false
                        tab = AppTab.SCAN
                    }
                }

                // External solana: link -> same strict validation as paste/camera, then Pay flow.
                val link = incomingLink
                LaunchedEffect(link) {
                    if (link == null) return@LaunchedEffect
                    incomingLink = null
                    when (val r = PayLink.fromInput(PayLink.Source.INTENT, link, network)) {
                        is PayLink.Result.Valid -> { payVm.reset(); payVm.submitLink(link.trim(), network, state.address); scanLinkError = null; tab = AppTab.SCAN; inPay = true }
                        is PayLink.Result.Invalid -> { scanLinkError = PayLink.classifyError(r.code, r.message, link.trim()); inPay = false; tab = AppTab.SCAN }
                    }
                }

                // Resume verification whenever the app returns to the foreground; stop while hidden.
                val owner = LocalLifecycleOwner.current
                DisposableEffect(owner, state.address) {
                    val obs = LifecycleEventObserver { _, e ->
                        val wallet = state.address
                        if (e == Lifecycle.Event.ON_START && wallet != null) {
                            receiveVm.startPolling(wallet)
                            payVm.resume(wallet, network)
                        }
                        if (e == Lifecycle.Event.ON_STOP) { receiveVm.stopPolling(); payVm.stop() }
                    }
                    owner.lifecycle.addObserver(obs)
                    onDispose { owner.lifecycle.removeObserver(obs) }
                }

                val walletNow = state.address
                // Action waiting for lazy wallet connection (Create QR on Receive, or Pay on PayScreen).
                var pendingCreate by remember { mutableStateOf<Triple<String, String?, String?>?>(null) }
                var pendingPayConnect by remember { mutableStateOf(false) }
                LaunchedEffect(walletNow) {
                    val w = walletNow ?: return@LaunchedEffect
                    pendingCreate?.let { (amount, recipient, label) ->
                        pendingCreate = null
                        receiveVm.submit(w, network, state.pricingCurrency, state.fiatEntry, amount, recipient ?: w, label)
                    }
                    if (pendingPayConnect || (inPay && pay.stage is PayStage.Request)) {
                        pendingPayConnect = false
                        payVm.backToRequest(network, w)
                    }
                }

                var receiveAddressSheet by remember { mutableStateOf(false) }
                val inFullScreenFlow = inPay || receive.invoice != null || selectedReceiptEntry != null || (devTools && walletNow != null)
                val showRootChrome = onboarded && ShellModel.showBottomBar(inFullScreenFlow)

                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    containerColor = BgPrimary,
                    topBar = {
                        if (showRootChrome) {
                            RootTopBar(
                                title = ShellModel.label(tab),
                                network = network,
                                walletAddress = walletNow,
                                onWalletChipClick = { tab = AppTab.WALLET },
                                // Receive: the connected-address chip opens the receive-address sheet.
                                onAddressChipClick = if (tab == AppTab.RECEIVE && receive.invoice == null) ({ receiveAddressSheet = true }) else null,
                            )
                        }
                    },
                    bottomBar = {
                        if (showRootChrome) {
                            AppBottomBar(selected = tab, onSelect = { tab = it; devTools = false; selectedReceiptEntry = null; if (it == AppTab.SCAN) scanLinkError = null })
                        }
                    },
                ) { innerPadding ->
                    val wallet = state.address
                    val pad = if (showRootChrome) Modifier.padding(innerPadding) else Modifier
                    if (!onboarded) {
                        OnboardingScreen(network = network, onDone = { appPrefs.edit().putBoolean("onboarded", true).apply(); onboarded = true })
                    } else if (devTools && wallet != null) {
                        DeveloperToolsScreen(
                            state = state,
                            onConnect = { viewModel.connect(this) },
                            onSignMessage = { viewModel.signMessage(this, "Hello from Android!") },
                            onCapabilities = { viewModel.capabilities(this) },
                            onSignV0 = { viewModel.signV0Test(this) },
                            onPrepare = { viewModel.preparePayment() },
                            onApprove = { viewModel.approveAndPay(this) },
                            onCancel = { viewModel.cancelPayment() },
                            onToggleNetwork = { viewModel.toggleNetwork() },
                            onSwapSol = { viewModel.prepareMainnetSwap("So11111111111111111111111111111111111111112", "SOL", 9) },
                            onSwapUsdt = { viewModel.prepareMainnetSwap("Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB", "USDT", 6) },
                            onDisconnect = { viewModel.disconnect() },
                            onOptions = { viewModel.paymentOptions() },
                            onReceive = { devTools = false; tab = AppTab.RECEIVE },
                            onScan = { devTools = false; scanLinkError = null; tab = AppTab.SCAN },
                            modifier = Modifier.padding(innerPadding),
                        )
                    } else if (selectedReceiptEntry != null) {
                        val cur = selectedReceiptEntry!!
                        ReceiptScreen(
                            entry = cur,
                            onBack = { selectedReceiptEntry = null },
                            onRefreshReceipt = {
                                receiveVm.refreshReceiptIfNeeded(cur)?.let { updated ->
                                    if (selectedReceiptEntry?.invoice?.id == cur.invoice.id) selectedReceiptEntry = updated
                                }
                            },
                            modifier = Modifier,
                        )
                    } else if (inPay) {
                        val stage = pay.stage
                        val back = { payVm.reset(); inPay = false }
                        // Payer gives up: also hints the merchant (only when nothing can be in flight; see PayFlow.cancel).
                        val cancel = { payVm.cancel(); inPay = false }
                        when (stage) {
                            is PayStage.Input, is PayStage.Resolving, is PayStage.Request, is PayStage.Building -> PayScreen(
                                stage = stage,
                                error = pay.error,
                                network = network,
                                payer = wallet,
                                onSubmit = { payVm.submitLink(it, network, wallet) },
                                onConnect = { pendingPayConnect = true; connectPromptReason = ConnectReason.PAY },
                                onReview = { mint -> wallet?.let { payVm.review(it, network, mint) } },
                                onScanAgain = { payVm.reset(); inPay = false; scanLinkError = null; tab = AppTab.SCAN },
                                onBack = cancel,
                                modifier = Modifier,
                            )
                            is PayStage.Failed, is PayStage.Waiting -> {
                                val view = if (stage is PayStage.Failed) stage.view else (stage as PayStage.Waiting).view
                                PaymentStatusScreen(
                                    view = view,
                                    network = network,
                                    explorerUrl = (stage as? PayStage.Waiting)?.explorerUrl,
                                    onAction = { action ->
                                        when (action) {
                                            StatusAction.REVIEW_AGAIN, StatusAction.TRY_AGAIN -> wallet?.let { payVm.reviewAgain(it, network) }
                                            StatusAction.SCAN_AGAIN -> { payVm.reset(); inPay = false; scanLinkError = null; tab = AppTab.SCAN }
                                            StatusAction.CHECK_AGAIN -> wallet?.let { payVm.checkAgain(it, network) }
                                            StatusAction.CLOSE -> cancel()
                                        }
                                    },
                                    modifier = Modifier,
                                )
                            }
                            else -> ReviewScreen(
                                stage = stage,
                                network = network,
                                onApprove = { wallet?.let { payVm.approve(viewModel.walletSessions(this), it, network) } },
                                onQuoteExpired = { deadline -> wallet?.let { payVm.refreshExpiredSwapReview(it, network, deadline) } },
                                onCancel = { payVm.backToRequest(network, wallet) },
                                onStopWaiting = { wallet?.let { payVm.cancelApprove(it, network) } },
                                onDone = back,
                                modifier = Modifier,
                            )
                        }
                    } else when (tab) {
                        AppTab.RECEIVE -> {
                            val inv = receive.invoice
                            if (inv != null) InvoiceQrScreen(
                                invoice = inv,
                                onCancel = { receiveVm.cancelLocally() },
                                onNew = { receiveVm.newRequest() },
                                onBackToReceive = { receiveVm.newRequest() },
                                onOpenHistory = { receiveVm.newRequest(); tab = AppTab.HISTORY },
                                onShowQrAgain = { receiveVm.dismissPayerCancelled() },
                                modifier = Modifier,
                            ) else ReceiveScreen(
                                connectedWallet = wallet,
                                network = network,
                                busy = receive.busy,
                                error = receive.error,
                                usdcAccountFound = receive.usdcAccountFound,
                                pricingCurrency = state.pricingCurrency,
                                fiatEntry = state.fiatEntry,
                                onFiatEntryChange = { viewModel.setFiatEntry(it) },
                                quote = receive.quote,
                                quoteLoading = receive.quoteLoading,
                                quoteError = receive.quoteError,
                                rateChanged = receive.rateChanged,
                                onRefreshQuote = { receiveVm.refreshQuote(state.pricingCurrency) },
                                onClearRateChanged = { receiveVm.clearRateChanged() },
                                onRecipientChanged = { addr -> receiveVm.checkUsdcAccount(addr, network) },
                                onCreate = { amount, recipient, label ->
                                    if (wallet == null) {
                                        pendingCreate = Triple(amount, recipient, label)
                                        connectPromptReason = ConnectReason.RECEIVE
                                    } else {
                                        receiveVm.submit(wallet, network, state.pricingCurrency, state.fiatEntry, amount, recipient ?: wallet, label)
                                    }
                                },
                                onClearError = { receiveVm.clearError() },
                                showAddressSheet = receiveAddressSheet,
                                onAddressSheetOpen = { receiveAddressSheet = true },
                                onAddressSheetDismiss = { receiveAddressSheet = false },
                                modifier = pad,
                            )
                        }
                        AppTab.HISTORY -> HistoryScreen(
                            journal = remember { Journals.get(application) },
                            walletAddress = wallet,
                            network = network,
                            onConnect = { viewModel.connect(this) },
                            onCreateRequest = { tab = AppTab.RECEIVE },
                            onScanToPay = { scanLinkError = null; tab = AppTab.SCAN },
                            onSelectEntry = { selectedReceiptEntry = it },
                            modifier = pad,
                        )
                        AppTab.SCAN -> ScanScreen(
                            network = network,
                            linkError = scanLinkError,
                            onValid = { text -> scanLinkError = null; payVm.reset(); payVm.submitLink(text, network, wallet); inPay = true },
                            onLinkError = { scanLinkError = it },
                            onOpenSettings = { tab = AppTab.SETTINGS },
                            modifier = pad,
                        )
                        AppTab.SETTINGS -> SettingsScreen(
                            mainnet = state.mainnet,
                            defaultExpirySeconds = state.defaultExpirySeconds,
                            busy = state.isLoading,
                            onSelectNetwork = { target ->
                                if (target != network) {
                                    receiveVm.newRequest()
                                    payVm.reset()
                                    scanLinkError = null
                                    viewModel.setNetwork(target)
                                }
                            },
                            onSelectExpiry = { seconds -> viewModel.setDefaultExpiry(seconds) },
                            pricingCurrency = state.pricingCurrency,
                            onSelectPricingCurrency = { c -> viewModel.setPricingCurrency(c) },
                            onDeveloperTools = if (debuggable && wallet != null) ({ devTools = true }) else null,
                            modifier = pad,
                        )
                        AppTab.WALLET -> WalletScreen(
                            address = wallet,
                            walletName = state.walletName,
                            network = network,
                            balances = state.walletBalances,
                            busy = state.isLoading,
                            onConnect = { viewModel.connect(this) },
                            onRefreshBalances = { viewModel.refreshBalances() },
                            onDisconnect = { viewModel.disconnect() },
                            modifier = pad,
                        )
                    }
                }

                connectPromptReason?.let { reason ->
                    ConnectPromptSheet(
                        reason = reason,
                        onConnect = {
                            connectPromptReason = null
                            viewModel.connect(this@MainActivity)
                        },
                        onDismiss = {
                            connectPromptReason = null
                            pendingCreate = null
                            pendingPayConnect = false
                        },
                    )
                }

                if (state.isConnecting) {
                    ConnectingSheet(
                        onCancel = {
                            pendingCreate = null
                            pendingPayConnect = false
                            viewModel.cancelConnect()
                        },
                    )
                }

                ShellModel.connectFailure(state.connectError)?.let { failure ->
                    ConnectFailureSheet(
                        failure = failure,
                        onRetry = {
                            viewModel.clearConnectError()
                            viewModel.connect(this@MainActivity)
                        },
                        onInstall = {
                            viewModel.clearConnectError()
                            pendingCreate = null
                            pendingPayConnect = false
                            runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://phantom.com/download"))) }
                        },
                        onDismiss = {
                            pendingCreate = null
                            pendingPayConnect = false
                            viewModel.clearConnectError()
                        },
                    )
                }
            }
        }
    }
}

/** Debug-only POC harness kept reachable via Settings only in debuggable builds with a connected wallet. */
@Composable
fun DeveloperToolsScreen(
    state: WalletUiState,
    onConnect: () -> Unit,
    onSignMessage: () -> Unit,
    onDisconnect: () -> Unit,
    modifier: Modifier = Modifier,
    onCapabilities: () -> Unit = {},
    onSignV0: () -> Unit = {},
    onPrepare: () -> Unit = {},
    onApprove: () -> Unit = {},
    onCancel: () -> Unit = {},
    onToggleNetwork: () -> Unit = {},
    onSwapSol: () -> Unit = {},
    onSwapUsdt: () -> Unit = {},
    onOptions: () -> Unit = {},
    onReceive: () -> Unit = {},
    onScan: () -> Unit = {},
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Android + Seeker Connect", style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        OutlinedButton(onClick = onToggleNetwork, enabled = !state.isLoading && state.pendingReview == null) {
            Text(if (state.mainnet) "Network: MAINNET (tap for devnet)" else "Network: devnet (tap for mainnet)")
        }
        if (state.address == null) {
            SeekerConnectButton(onClick = onConnect, enabled = !state.isLoading)
        } else {
            Text("Connected: ${state.address.take(4)}…${state.address.takeLast(4)}", style = MaterialTheme.typography.bodyLarge)
            Button(onClick = onReceive, enabled = !state.isLoading) { Text("Receive: request USDC payment") }
            Button(onClick = onScan, enabled = !state.isLoading) { Text("Scan to pay") }
            Button(onClick = onSignMessage, enabled = !state.isLoading) { Text("Sign message") }
            Button(onClick = onCapabilities, enabled = !state.isLoading) { Text("Wallet capabilities") }
            Button(onClick = onSignV0, enabled = !state.isLoading) { Text("Sign v0 test tx (no send)") }
            if (state.mainnet) {
                Button(onClick = onOptions, enabled = !state.isLoading && state.pendingReview == null) {
                    Text("D: Payment options for 0.1 USDC (CoinGecko, read-only)")
                }
                Button(onClick = onSwapSol, enabled = !state.isLoading && state.pendingReview == null) {
                    Text("C5: Prepare 0.1 USDC paid with SOL (mainnet)")
                }
                Button(onClick = onSwapUsdt, enabled = !state.isLoading && state.pendingReview == null) {
                    Text("C5: Prepare 0.1 USDC paid with USDT (mainnet)")
                }
            } else {
                Button(onClick = onPrepare, enabled = !state.isLoading && state.pendingReview == null) {
                    Text("B4: Prepare devnet payment 0.1 USDC")
                }
            }
            state.pendingReview?.let { review ->
                Text(text = review, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                Button(onClick = onApprove, enabled = !state.isLoading) {
                    Text(if (state.mainnet) "Approve & pay (MAINNET, real funds)" else "Approve & pay (devnet)")
                }
                OutlinedButton(onClick = onCancel, enabled = !state.isLoading) { Text("Cancel") }
            }
            OutlinedButton(onClick = onDisconnect, enabled = !state.isLoading) { Text("Disconnect") }
        }
        state.message?.let { Text(text = it, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center) }
    }
}

@Preview(showBackground = true)
@Composable
fun DeveloperToolsDisconnectedPreview() {
    AndroidTheme {
        DeveloperToolsScreen(state = WalletUiState(), onConnect = {}, onSignMessage = {}, onDisconnect = {})
    }
}
