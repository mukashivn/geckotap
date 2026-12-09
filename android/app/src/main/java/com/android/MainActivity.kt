package com.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.android.ui.theme.AndroidTheme
import com.solanamobile.seekerconnect.compose.SeekerConnectButton
import com.solanamobile.seekerconnect.compose.SeekerConnectDialogs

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
        enableEdgeToEdge()
        if (savedInstanceState == null && intent?.action == Intent.ACTION_VIEW) incomingLink = intent.dataString ?: ""

        setContent {
            AndroidTheme {
                val viewModel: MainViewModel = viewModel()
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                val receiveVm: ReceiveViewModel = viewModel()
                val receive by receiveVm.state.collectAsStateWithLifecycle()
                val payVm: PayViewModel = viewModel()
                val pay by payVm.state.collectAsStateWithLifecycle()
                var inReceive by rememberSaveable { mutableStateOf(false) }
                var inPay by rememberSaveable { mutableStateOf(false) }
                var inScan by rememberSaveable { mutableStateOf(false) }
                var scanError by rememberSaveable { mutableStateOf<String?>(null) }
                val network = if (state.mainnet) Network.MAINNET else Network.DEVNET
                // A payment resumed after a restart or a foreground return must be visible.
                LaunchedEffect(pay.stage) { if (pay.stage is PayStage.Working || pay.stage is PayStage.Done || pay.stage is PayStage.Waiting) inPay = true }

                // External solana: link: same strict validation as paste/camera, then the normal Pay flow.
                val link = incomingLink
                LaunchedEffect(link) {
                    if (link == null) return@LaunchedEffect
                    incomingLink = null
                    when (val r = PayLink.fromInput(PayLink.Source.INTENT, link, network)) {
                        is PayLink.Result.Valid -> { payVm.reset(); payVm.submitLink(link.trim(), network, state.address); scanError = null; inScan = false; inReceive = false; inPay = true }
                        is PayLink.Result.Invalid -> { scanError = r.message; inPay = false; inReceive = false; inScan = true }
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

                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    val wallet = state.address
                    if (inReceive && wallet != null) {
                        val inv = receive.invoice
                        if (inv != null) InvoiceQrScreen(
                            invoice = inv,
                            onCancel = { receiveVm.cancelLocally() },
                            onNew = { receiveVm.newRequest() },
                            modifier = Modifier.padding(innerPadding),
                        ) else ReceiveScreen(
                            connectedWallet = wallet, network = network, busy = receive.busy, error = receive.error,
                            onCreate = { amount, recipient, label -> receiveVm.create(wallet, network, amount, recipient, label) },
                            onBack = { receiveVm.clearError(); inReceive = false },
                            modifier = Modifier.padding(innerPadding),
                        )
                    } else if (inScan && !inPay) {
                        ScanScreen(
                            network = network, initialError = scanError,
                            onValid = { text -> scanError = null; inScan = false; payVm.reset(); payVm.submitLink(text, network, wallet); inPay = true },
                            onBack = { scanError = null; inScan = false },
                            modifier = Modifier.padding(innerPadding),
                        )
                    } else if (inPay) {
                        val stage = pay.stage
                        val back = { payVm.reset(); inPay = false }
                        when (stage) {
                            is PayStage.Input, is PayStage.Resolving, is PayStage.Request, is PayStage.Building -> PayScreen(
                                stage = stage, error = pay.error, network = network, payer = wallet,
                                onSubmit = { payVm.submitLink(it, network, wallet) },
                                onConnect = { viewModel.connect(this) },
                                onReview = { if (wallet != null) payVm.review(wallet, network) },
                                onBack = back,
                                modifier = Modifier.padding(innerPadding),
                            )
                            is PayStage.Failed, is PayStage.Waiting -> {
                                val view = if (stage is PayStage.Failed) stage.view else (stage as PayStage.Waiting).view
                                PaymentStatusScreen(
                                    view = view, network = network, explorerUrl = (stage as? PayStage.Waiting)?.explorerUrl,
                                    onAction = { action ->
                                        when (action) {
                                            StatusAction.REVIEW_AGAIN, StatusAction.TRY_AGAIN ->
                                                if (wallet != null) payVm.reviewAgain(wallet, network) else payVm.backToRequest(network, wallet)
                                            StatusAction.SCAN_AGAIN -> { payVm.reset(); inPay = false; scanError = null; inScan = true }
                                            StatusAction.CHECK_AGAIN -> if (wallet != null) payVm.checkAgain(wallet, network)
                                            StatusAction.CLOSE -> back()
                                        }
                                    },
                                    modifier = Modifier.padding(innerPadding),
                                )
                            }
                            else -> ReviewScreen(
                                stage = stage, network = network,
                                onApprove = { if (wallet != null) payVm.approve(viewModel.walletSessions(this), wallet, network) },
                                onCancel = { payVm.backToRequest(network, wallet) },
                                onReview = { if (wallet != null) payVm.reviewAgain(wallet, network) else payVm.backToRequest(network, wallet) },
                                onDone = back,
                                modifier = Modifier.padding(innerPadding),
                            )
                        }
                    } else WalletScreen(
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
                        onReceive = { inReceive = true },
                        onScan = { scanError = null; inScan = true },
                        modifier = Modifier.padding(innerPadding),
                    )
                }
                SeekerConnectDialogs(viewModel.dialogs)
            }
        }
    }
}

@Composable
fun WalletScreen(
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
        Text(
            text = "Android + Seeker Connect",
            style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center,
        )
        OutlinedButton(onClick = onToggleNetwork, enabled = !state.isLoading && state.pendingReview == null) {
            Text(if (state.mainnet) "Network: MAINNET (tap for devnet)" else "Network: devnet (tap for mainnet)")
        }
        if (state.address == null) {
            SeekerConnectButton(onClick = onConnect, enabled = !state.isLoading)
        } else {
            Text(
                text = "Connected: ${state.address.take(4)}…${state.address.takeLast(4)}",
                style = MaterialTheme.typography.bodyLarge,
            )
            Button(onClick = onReceive, enabled = !state.isLoading) {
                Text("Receive: request USDC payment")
            }
            Button(onClick = onScan, enabled = !state.isLoading) {
                Text("Scan to pay")
            }
            Button(onClick = onSignMessage, enabled = !state.isLoading) {
                Text("Sign message")
            }
            Button(onClick = onCapabilities, enabled = !state.isLoading) {
                Text("Wallet capabilities")
            }
            Button(onClick = onSignV0, enabled = !state.isLoading) {
                Text("Sign v0 test tx (no send)")
            }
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
                OutlinedButton(onClick = onCancel, enabled = !state.isLoading) {
                    Text("Cancel")
                }
            }
            OutlinedButton(onClick = onDisconnect, enabled = !state.isLoading) {
                Text("Disconnect")
            }
        }
        state.message?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
fun WalletScreenDisconnectedPreview() {
    AndroidTheme {
        WalletScreen(
            state = WalletUiState(),
            onConnect = {},
            onSignMessage = {},
            onDisconnect = {},
        )
    }
}

@Preview(showBackground = true)
@Composable
fun WalletScreenConnectedPreview() {
    AndroidTheme {
        WalletScreen(
            state = WalletUiState(address = "Ho5vmods3ZvjAegHJ8mZTnDa1zbp2Rw4HDNy8Ni2bjfU"),
            onConnect = {},
            onSignMessage = {},
            onDisconnect = {},
        )
    }
}
