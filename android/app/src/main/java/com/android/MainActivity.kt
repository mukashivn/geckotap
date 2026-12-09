package com.android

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
import androidx.compose.runtime.getValue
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
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            AndroidTheme {
                val viewModel: MainViewModel = viewModel()
                val state by viewModel.uiState.collectAsStateWithLifecycle()

                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    WalletScreen(
                        state = state,
                        onConnect = { viewModel.connect(this) },
                        onSignMessage = { viewModel.signMessage(this, "Hello from Android!") },
                        onCapabilities = { viewModel.capabilities(this) },
                        onSignV0 = { viewModel.signV0Test(this) },
                        onPrepare = { viewModel.preparePayment() },
                        onApprove = { viewModel.approveAndPay(this) },
                        onCancel = { viewModel.cancelPayment() },
                        onDuplicate = { viewModel.prepareDuplicatePayment() },
                        onToggleNetwork = { viewModel.toggleNetwork() },
                        onSwapSol = { viewModel.prepareMainnetSwap("So11111111111111111111111111111111111111112", "SOL", 9) },
                        onSwapUsdt = { viewModel.prepareMainnetSwap("Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB", "USDT", 6) },
                        onDisconnect = { viewModel.disconnect() },
                        onOptions = { viewModel.paymentOptions() },
                        onD2 = { viewModel.diagnosticSignAndSend(this) },
                        onD3 = { viewModel.diagnosticVariant(this, "noMemoRef") },
                        onD4 = { viewModel.diagnosticVariant(this, "noTransfer") },
                        onD5 = { viewModel.diagnosticVariant(this, "noRef") },
                        onD6 = { viewModel.diagnosticVariant(this, "noMemo") },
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
    onDuplicate: () -> Unit = {},
    onToggleNetwork: () -> Unit = {},
    onSwapSol: () -> Unit = {},
    onSwapUsdt: () -> Unit = {},
    onOptions: () -> Unit = {},
    onD2: () -> Unit = {},
    onD3: () -> Unit = {},
    onD4: () -> Unit = {},
    onD5: () -> Unit = {},
    onD6: () -> Unit = {},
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
                Text(
                    text = "Diagnostics (sign-only, app never sends; CANCEL in wallet):",
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                )
                OutlinedButton(onClick = onD3, enabled = !state.isLoading && state.pendingReview == null) {
                    Text("D3: SOL swap + transfer, NO memo/ref")
                }
                OutlinedButton(onClick = onD4, enabled = !state.isLoading && state.pendingReview == null) {
                    Text("D4: SOL swap only, NO transfer")
                }
                OutlinedButton(onClick = onD5, enabled = !state.isLoading && state.pendingReview == null) {
                    Text("D5: swap + transfer + memo, NO ref")
                }
                OutlinedButton(onClick = onD6, enabled = !state.isLoading && state.pendingReview == null) {
                    Text("D6: swap + transfer + ref, NO memo")
                }
            } else {
                Button(onClick = onPrepare, enabled = !state.isLoading && state.pendingReview == null) {
                    Text("B4: Prepare devnet payment 0.1 USDC")
                }
                OutlinedButton(onClick = onDuplicate, enabled = !state.isLoading && state.pendingReview == null) {
                    Text("T19: Pay same invoice again")
                }
            }
            state.pendingReview?.let { review ->
                Text(text = review, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                Button(onClick = onApprove, enabled = !state.isLoading) {
                    Text(if (state.mainnet) "Approve & pay (MAINNET, real funds)" else "Approve & pay (devnet)")
                }
                if (state.mainnet) {
                    Text(
                        text = "D2 diagnostic: wallet signs AND SENDS immediately (app cannot re-verify before broadcast). For the test, CANCEL in the wallet.",
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                    )
                    OutlinedButton(onClick = onD2, enabled = !state.isLoading) {
                        Text("D2 DIAGNOSTIC: signAndSend (CANCEL IN WALLET)")
                    }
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
