package com.android

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.ui.GeckoIcon
import com.android.ui.GeckoSymbol
import com.android.ui.theme.BgPrimary
import com.android.ui.theme.BorderSubtle
import com.android.ui.theme.ErrorContainer
import com.android.ui.theme.ErrorRed
import com.android.ui.theme.GeckoGreen
import com.android.ui.theme.GeckoMint
import com.android.ui.theme.GeckoOnGreen
import com.android.ui.theme.InfoBlue
import com.android.ui.theme.SurfaceCard
import com.android.ui.theme.SurfaceElevated
import com.android.ui.theme.TabularFigureStyle
import com.android.ui.theme.TextDisabled
import com.android.ui.theme.TextPrimary
import com.android.ui.theme.TextSecondary
import com.android.ui.theme.WarnAmber
import kotlinx.coroutines.delay

/** W61–W64: Wallet tab — explanation/Connect (W61), Connected + RPC balances (W62/W63), Disconnect sheet (W64). */
@Composable
fun WalletScreen(
    address: String?,
    walletName: String,
    network: Network,
    balances: WalletBalances?,
    busy: Boolean,
    onConnect: () -> Unit,
    onRefreshBalances: () -> Unit,
    onDisconnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var showDisconnectSheet by remember { mutableStateOf(false) }

    if (address == null) {
        WalletNotConnectedContent(busy = busy, onConnect = onConnect, modifier = modifier)
    } else {
        WalletConnectedContent(
            address = address,
            walletName = walletName,
            network = network,
            balances = balances ?: WalletBalances(network),
            busy = busy,
            onRefresh = onRefreshBalances,
            onAskDisconnect = { showDisconnectSheet = true },
            modifier = modifier,
        )
    }

    if (showDisconnectSheet) {
        DisconnectConfirmSheet(
            onConfirm = {
                showDisconnectSheet = false
                onDisconnect()
            },
            onDismiss = { showDisconnectSheet = false },
        )
    }
}

/** W61: Wallet tab, not connected. */
@Composable
private fun WalletNotConnectedContent(
    busy: Boolean,
    onConnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Surface(
                modifier = Modifier.size(96.dp),
                shape = CircleShape,
                color = SurfaceCard,
                border = BorderStroke(1.dp, BorderSubtle),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    GeckoIcon(GeckoSymbol.ACCOUNT_BALANCE_WALLET, GeckoGreen, size = 44.dp)
                }
            }
            Spacer(Modifier.height(20.dp))
            Text(
                text = "No wallet connected",
                color = TextPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = "Connect the Solana wallet app you already use, such as Phantom or Solflare. GeckoTap never sees your seed phrase or private keys.",
                color = TextSecondary,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(24.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = SurfaceCard,
                border = BorderStroke(1.dp, BorderSubtle),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    BenefitRow("Receive USDC to your own address")
                    BenefitRow("Pay with tokens you hold")
                    BenefitRow("Approve every payment in your wallet")
                }
            }
        }

        Column(
            modifier = Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Button(
                onClick = onConnect,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    GeckoIcon(GeckoSymbol.ACCOUNT_BALANCE_WALLET, GeckoOnGreen, size = 20.dp)
                    Text("Connect wallet", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
            }
            Text("You can disconnect at any time.", color = TextSecondary, fontSize = 12.sp)
        }
    }
}

@Composable
private fun BenefitRow(text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        GeckoIcon(GeckoSymbol.CHECK, GeckoGreen, size = 20.dp)
        Text(text, color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

/** W62 + W63: Wallet connected — full address + copy, USDC & SOL balances (token amounts only), honest unavailable fallback. */
@Composable
private fun WalletConnectedContent(
    address: String,
    walletName: String,
    network: Network,
    balances: WalletBalances,
    busy: Boolean,
    onRefresh: () -> Unit,
    onAskDisconnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1_600); copied = false } }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(balances.updatedAtMs) {
        while (balances.updatedAtMs != null) {
            nowMs = System.currentTimeMillis()
            delay(1_000)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Card 1: Wallet identity + full address with copy
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = SurfaceCard,
            border = BorderStroke(1.dp, BorderSubtle),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Surface(
                            modifier = Modifier.size(40.dp),
                            shape = CircleShape,
                            color = SurfaceElevated,
                            border = BorderStroke(1.dp, BorderSubtle),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                GeckoIcon(GeckoSymbol.ACCOUNT_BALANCE_WALLET, GeckoGreen, size = 20.dp)
                            }
                        }
                        Text(walletName, color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                    Surface(
                        shape = CircleShape,
                        color = GeckoGreen.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, GeckoGreen.copy(alpha = 0.35f)),
                    ) {
                        Text(
                            text = "Connected",
                            color = GeckoMint,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                        )
                    }
                }
                HorizontalDivider(color = BorderSubtle)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = address,
                        color = TextSecondary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        modifier = Modifier.weight(1f),
                    )
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = SurfaceElevated,
                        border = BorderStroke(1.dp, BorderSubtle),
                        modifier = Modifier.clip(RoundedCornerShape(12.dp)).clickable {
                            copyAddressToClipboard(context, address)
                            copied = true
                        },
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            GeckoIcon(if (copied) GeckoSymbol.CHECK else GeckoSymbol.CONTENT_COPY, if (copied) GeckoGreen else TextPrimary, size = 18.dp)
                            Text(if (copied) "Copied" else "Copy address", color = if (copied) GeckoGreen else TextSecondary, fontSize = 10.sp)
                        }
                    }
                }
            }
        }

        // Card 2: Balances on active network (token amounts only; unavailable never invented)
        val netName = if (network == Network.MAINNET) "Mainnet" else "Devnet"
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = SurfaceCard,
            border = BorderStroke(1.dp, BorderSubtle),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Balances on $netName", color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)

                BalanceRow(
                    badgeText = "$",
                    badgeBg = InfoBlue.copy(alpha = 0.14f),
                    badgeTint = InfoBlue,
                    symbol = "USDC",
                    subtitle = "USD Coin",
                    reading = balances.usdc,
                    formatValue = { "${WalletBalanceReader.formatUsdc(it)} USDC" },
                    unavailableText = "USDC —",
                )
                HorizontalDivider(color = BorderSubtle)
                BalanceRow(
                    badgeText = "S",
                    badgeBg = GeckoGreen.copy(alpha = 0.14f),
                    badgeTint = GeckoGreen,
                    symbol = "SOL",
                    subtitle = "For network fees",
                    reading = balances.sol,
                    formatValue = { "${WalletBalanceReader.formatSol(it)} SOL" },
                    unavailableText = "SOL —",
                )

                if (balances.anyUnavailable) {
                    // W63 Balance unavailable warning + Retry
                    Surface(
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = SurfaceElevated,
                        border = BorderStroke(1.dp, BorderSubtle),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                                GeckoIcon(GeckoSymbol.WARNING, WarnAmber, size = 18.dp, modifier = Modifier.padding(top = 1.dp))
                                Text(
                                    "Balance unavailable. GeckoTap could not read Solana right now.",
                                    color = WarnAmber,
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp,
                                )
                            }
                            TextButton(onClick = onRefresh) {
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                                    GeckoIcon(GeckoSymbol.REFRESH, GeckoGreen, size = 16.dp)
                                    Text("Retry", color = GeckoGreen, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val ageSec = balances.updatedAtMs?.let { ((nowMs - it) / 1000).coerceAtLeast(0) }
                        Text(
                            text = if (ageSec != null) "Read from Solana · updated ${ageSec}s ago" else "Reading from Solana…",
                            color = TextSecondary,
                            style = TabularFigureStyle,
                            fontSize = 11.sp,
                        )
                        IconButton(onClick = onRefresh, modifier = Modifier.size(32.dp)) {
                            GeckoIcon(GeckoSymbol.REFRESH, TextSecondary, size = 16.dp, contentDescription = "Refresh balances")
                        }
                    }
                }
            }
        }

        // Info banner
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = SurfaceCard,
            border = BorderStroke(1.dp, InfoBlue.copy(alpha = 0.5f)),
        ) {
            Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
                GeckoIcon(GeckoSymbol.INFO, InfoBlue, size = 20.dp)
                Text(
                    "GeckoTap is non-custodial. Funds stay in your wallet until you approve a payment.",
                    color = TextSecondary,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                )
            }
        }

        Spacer(Modifier.weight(1f, fill = true))

        OutlinedButton(
            onClick = onAskDisconnect,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp).height(52.dp),
            shape = RoundedCornerShape(28.dp),
            border = BorderStroke(1.dp, ErrorRed.copy(alpha = 0.4f)),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                GeckoIcon(GeckoSymbol.LOGOUT, ErrorRed, size = 18.dp)
                Text("Disconnect wallet", color = ErrorRed, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun BalanceRow(
    badgeText: String,
    badgeBg: androidx.compose.ui.graphics.Color,
    badgeTint: androidx.compose.ui.graphics.Color,
    symbol: String,
    subtitle: String,
    reading: BalanceReading,
    formatValue: (Long) -> String,
    unavailableText: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(36.dp).background(badgeBg, CircleShape), contentAlignment = Alignment.Center) {
                Text(badgeText, color = badgeTint, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
            Column {
                Text(symbol, color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                Text(subtitle, color = TextSecondary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        when (reading) {
            BalanceReading.Loading -> Text("Loading…", color = TextDisabled, fontSize = 14.sp, maxLines = 1, softWrap = false)
            is BalanceReading.Available -> Text(
                text = formatValue(reading.atomic),
                color = TextPrimary,
                style = TabularFigureStyle,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
            )
            BalanceReading.Unavailable -> Text(
                text = unavailableText,
                color = TextDisabled,
                style = TabularFigureStyle,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/** W64: Disconnect confirmation sheet. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DisconnectConfirmSheet(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = SurfaceCard,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 24.dp).padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.size(72.dp).background(ErrorContainer, CircleShape), contentAlignment = Alignment.Center) {
                GeckoIcon(GeckoSymbol.LOGOUT, ErrorRed, size = 32.dp)
            }
            Spacer(Modifier.height(18.dp))
            Text("Disconnect wallet?", color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(10.dp))
            Text(
                "GeckoTap will forget this wallet on this phone. History stays on the phone. You can connect again at any time.",
                color = TextSecondary,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(24.dp))
            Button(
                onClick = onConfirm,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = ErrorRed, contentColor = BgPrimary),
            ) {
                Text("Disconnect", fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                Text("Cancel", color = TextSecondary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}
