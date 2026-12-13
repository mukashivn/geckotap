package com.android

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.ui.GeckoIcon
import com.android.ui.GeckoSymbol
import com.android.ui.theme.BorderSubtle
import com.android.ui.theme.ErrorContainer
import com.android.ui.theme.ErrorRed
import com.android.ui.theme.GeckoGreen
import com.android.ui.theme.GeckoOnGreen
import com.android.ui.theme.InfoBlue
import com.android.ui.theme.InfoContainer
import com.android.ui.theme.SurfaceCard
import com.android.ui.theme.SurfaceElevated
import com.android.ui.theme.TabularFigureStyle
import com.android.ui.theme.TextPrimary
import com.android.ui.theme.TextSecondary
import com.android.ui.theme.WarnAmber
import com.android.ui.theme.WarnContainer

/** W41–W43: Local-only payment history grouped by day with Received/Paid switcher and no-wallet/empty states. */
@Composable
fun HistoryScreen(
    journal: PaymentJournal,
    walletAddress: String?,
    network: Network,
    onConnect: () -> Unit,
    onCreateRequest: () -> Unit,
    onScanToPay: () -> Unit,
    onSelectEntry: (HistoryModel.HistoryEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (walletAddress == null) {
        // W43 No wallet connected
        Column(
            modifier = modifier.fillMaxSize().padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(Modifier.size(96.dp).background(SurfaceElevated, CircleShape), contentAlignment = Alignment.Center) {
                GeckoIcon(GeckoSymbol.ACCOUNT_BALANCE_WALLET, GeckoGreen, size = 40.dp)
            }
            Spacer(Modifier.height(22.dp))
            Text("Connect a wallet to see your payments", color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(8.dp))
            Text("History is kept on this phone per wallet and network.", color = TextSecondary, fontSize = 14.sp, lineHeight = 20.sp, textAlign = TextAlign.Center)
            Spacer(Modifier.height(28.dp))
            Button(
                onClick = onConnect,
                modifier = Modifier.height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
                contentPadding = PaddingValues(horizontal = 32.dp),
            ) {
                Text("Connect wallet", fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
        }
        return
    }

    var direction by rememberSaveable { mutableStateOf(Direction.RECEIVED) }
    val groups = remember(walletAddress, network, direction, journal.invoices(walletAddress, network, direction), journal.receipts(walletAddress, network)) {
        HistoryModel.buildGroups(journal, walletAddress, network, direction)
    }

    Column(modifier = modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        // Segmented control: Received | Paid
        Surface(
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 14.dp),
            shape = CircleShape,
            color = SurfaceCard,
            border = BorderStroke(1.dp, BorderSubtle),
        ) {
            Row(Modifier.fillMaxWidth().padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                DirectionSegment(
                    label = "Received",
                    selected = direction == Direction.RECEIVED,
                    onClick = { direction = Direction.RECEIVED },
                    modifier = Modifier.weight(1f),
                )
                DirectionSegment(
                    label = "Paid",
                    selected = direction == Direction.PAID,
                    onClick = { direction = Direction.PAID },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        if (groups.isEmpty()) {
            // W42 Empty state
            Column(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Box(Modifier.size(96.dp).background(SurfaceCard, CircleShape), contentAlignment = Alignment.Center) {
                    GeckoIcon(GeckoSymbol.RECEIPT_LONG, TextSecondary, size = 42.dp)
                }
                Spacer(Modifier.height(20.dp))
                Text("No payments yet", color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Payments you receive or make on ${if (network == Network.MAINNET) "Mainnet" else "Devnet"} appear here. History stays on this phone only.",
                    color = TextSecondary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(28.dp))
                OutlinedButton(
                    onClick = if (direction == Direction.RECEIVED) onCreateRequest else onScanToPay,
                    modifier = Modifier.height(52.dp),
                    shape = RoundedCornerShape(28.dp),
                    border = BorderStroke(1.dp, BorderSubtle),
                    contentPadding = PaddingValues(horizontal = 28.dp),
                ) {
                    Text(
                        text = if (direction == Direction.RECEIVED) "Create a request" else "Scan to pay",
                        color = TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        } else {
            // W41 Day groups + rows
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                groups.forEach { group ->
                    item(key = "hdr-${group.header}") {
                        Text(
                            text = group.header,
                            color = TextSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.8.sp,
                            modifier = Modifier.padding(top = 8.dp, bottom = 2.dp, start = 4.dp),
                        )
                    }
                    items(group.entries, key = { it.invoice.id }) { entry ->
                        HistoryRowCard(entry = entry, onClick = { onSelectEntry(entry) })
                    }
                }
            }
        }
    }
}

@Composable
private fun DirectionSegment(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.height(40.dp).clip(CircleShape).clickable(role = Role.Tab, onClick = onClick),
        shape = CircleShape,
        color = if (selected) SurfaceElevated else Color.Transparent,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = label,
                color = if (selected) TextPrimary else TextSecondary,
                fontSize = 14.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            )
        }
    }
}

@Composable
private fun HistoryRowCard(
    entry: HistoryModel.HistoryEntry,
    onClick: () -> Unit,
) {
    val isUsdc = entry.inputSymbol == "USDC"
    Surface(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(role = Role.Button, onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = SurfaceCard,
        border = BorderStroke(1.dp, BorderSubtle),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(modifier = Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    modifier = Modifier.size(40.dp),
                    shape = CircleShape,
                    color = if (isUsdc) InfoContainer else SurfaceElevated,
                    border = BorderStroke(1.dp, if (isUsdc) InfoBlue.copy(alpha = 0.35f) else BorderSubtle),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = entry.inputSymbol.take(4),
                            color = if (isUsdc) InfoBlue else TextPrimary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = HistoryModel.exactUsdcText(entry.invoice.amountAtomic) + (entry.invoice.fiat?.let { " · ${FiatPricing.priceText(it)}" } ?: ""),
                        color = TextPrimary,
                        style = TabularFigureStyle,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "${ShellModel.shortAddress(entry.counterparty)} • ${HistoryModel.formatLocalTime(entry.timestampMs)}",
                        color = TextSecondary,
                        style = TabularFigureStyle,
                        fontSize = 12.sp,
                    )
                }
            }

            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                StatusPill(entry.status)
                entry.flags.forEach { flag -> StatusPill(flag) }
            }
        }
    }
}

@Composable
internal fun StatusPill(status: HistoryModel.BadgeStatus) {
    val (bg, fg, border) = when (status) {
        HistoryModel.BadgeStatus.FINALIZED, HistoryModel.BadgeStatus.CONFIRMED ->
            Triple(GeckoGreen.copy(alpha = 0.14f), GeckoGreen, GeckoGreen.copy(alpha = 0.35f))
        HistoryModel.BadgeStatus.FAILED ->
            Triple(ErrorContainer, ErrorRed, ErrorRed.copy(alpha = 0.4f))
        HistoryModel.BadgeStatus.EXPIRED, HistoryModel.BadgeStatus.LATE, HistoryModel.BadgeStatus.DUPLICATE ->
            Triple(WarnContainer, WarnAmber, WarnAmber.copy(alpha = 0.4f))
        HistoryModel.BadgeStatus.PENDING ->
            Triple(SurfaceElevated, TextSecondary, BorderSubtle)
    }
    Surface(shape = CircleShape, color = bg, border = BorderStroke(1.dp, border)) {
        Text(
            text = status.label,
            color = fg,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
        )
    }
}
