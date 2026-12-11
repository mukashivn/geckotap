package com.android

import android.content.Intent
import android.net.Uri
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.ui.GeckoIcon
import com.android.ui.GeckoSymbol
import com.android.ui.theme.BgPrimary
import com.android.ui.theme.BorderSubtle
import com.android.ui.theme.ErrorContainer
import com.android.ui.theme.ErrorRed
import com.android.ui.theme.GeckoGreen
import com.android.ui.theme.GeckoOnGreen
import com.android.ui.theme.SurfaceCard
import com.android.ui.theme.SurfaceElevated
import com.android.ui.theme.TextPrimary
import com.android.ui.theme.TextSecondary
import com.android.ui.theme.WarnAmber
import com.android.ui.theme.WarnContainer

/**
 * W3E–W3L: Failure and unknown-status recovery screens (FR-016, FR-017).
 * Unknown/waiting states never offer a retry or pay action; only read-only Check again or Close.
 */
@Composable
fun PaymentStatusScreen(
    view: StatusView,
    network: Network,
    explorerUrl: String?,
    onAction: (StatusAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(BgPrimary)
            .navigationBarsPadding(),
    ) {
        TopFlowBar(title = "Payment", network = network, useCloseIcon = false, onBack = { onAction(StatusAction.CLOSE) })

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            if (view.doNotPayAgain) {
                // W3G Impossible-to-miss amber warning header + do-not-pay-again guidance
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    color = WarnContainer,
                    border = BorderStroke(1.dp, WarnAmber),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        GeckoIcon(GeckoSymbol.WARNING, WarnAmber, size = 64.dp)
                        Surface(shape = CircleShape, color = WarnAmber) {
                            Text(
                                "Do not pay again",
                                color = BgPrimary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                            )
                        }
                        Text(view.title, color = TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                    }
                }
                Spacer(Modifier.height(16.dp))
                Text(view.message, color = TextSecondary, fontSize = 14.sp, lineHeight = 20.sp, textAlign = TextAlign.Center)
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), color = WarnAmber, strokeWidth = 2.dp)
                    Text("Checking automatically when you return to GeckoTap", color = TextSecondary, fontSize = 12.sp)
                }
                explorerUrl?.let { url ->
                    Spacer(Modifier.height(20.dp))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = SurfaceCard,
                        border = BorderStroke(1.dp, BorderSubtle),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } }
                                .padding(16.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("View on Solscan", color = GeckoGreen, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                            GeckoIcon(GeckoSymbol.OPEN_IN_NEW, GeckoGreen, size = 18.dp)
                        }
                    }
                }
            } else {
                val (circleBg, iconTint, symbol) = statusIconFor(view.kind)
                Box(Modifier.size(96.dp).background(circleBg, CircleShape), contentAlignment = Alignment.Center) {
                    GeckoIcon(symbol, iconTint, size = 44.dp)
                }
                Spacer(Modifier.height(16.dp))
                val badge = if (view.kind == FailureKind.FAILED_ONCHAIN) "Failed" else "Not sent"
                Surface(
                    shape = CircleShape,
                    color = if (view.kind == FailureKind.TX_MISMATCH || view.kind == FailureKind.CHECK_UNAVAILABLE || view.kind == FailureKind.FAILED_ONCHAIN) ErrorContainer else SurfaceElevated,
                    border = BorderStroke(1.dp, BorderSubtle),
                ) {
                    Text(
                        badge,
                        color = if (view.kind == FailureKind.TX_MISMATCH || view.kind == FailureKind.CHECK_UNAVAILABLE || view.kind == FailureKind.FAILED_ONCHAIN) ErrorRed else TextSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    )
                }
                Spacer(Modifier.height(14.dp))
                Text(view.title, color = TextPrimary, fontSize = 24.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                Spacer(Modifier.height(10.dp))
                Text(view.message, color = TextSecondary, fontSize = 14.sp, lineHeight = 20.sp, textAlign = TextAlign.Center)
                if (view.kind == FailureKind.CHECK_UNAVAILABLE) {
                    Spacer(Modifier.height(20.dp))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = SurfaceCard,
                        border = BorderStroke(1.dp, BorderSubtle),
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("Check", color = TextSecondary, fontSize = 13.sp)
                                Text("Could not check with Solana", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            }
                            HorizontalDivider(color = BorderSubtle)
                            Text("Nothing was signed or sent.", color = TextSecondary, fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            view.actions.forEachIndexed { i, action ->
                when {
                    view.doNotPayAgain && action == StatusAction.CHECK_AGAIN -> OutlinedButton(
                        onClick = { onAction(action) },
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                        shape = RoundedCornerShape(28.dp),
                        border = BorderStroke(1.dp, WarnAmber),
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            GeckoIcon(GeckoSymbol.REFRESH, WarnAmber, size = 18.dp)
                            Text(action.label, color = WarnAmber, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    view.doNotPayAgain && action == StatusAction.CLOSE -> TextButton(
                        onClick = { onAction(action) },
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                    ) { Text("Close (keeps checking)", color = TextSecondary, fontSize = 14.sp) }
                    i == 0 && action != StatusAction.CLOSE -> Button(
                        onClick = { onAction(action) },
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                        shape = RoundedCornerShape(28.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
                    ) { Text(action.label, fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                    else -> TextButton(
                        onClick = { onAction(action) },
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                    ) { Text(action.label, color = TextSecondary, fontSize = 15.sp) }
                }
            }
        }
    }
}

private fun statusIconFor(kind: FailureKind): Triple<androidx.compose.ui.graphics.Color, androidx.compose.ui.graphics.Color, GeckoSymbol> = when (kind) {
    FailureKind.WALLET_REJECTED -> Triple(ErrorContainer, ErrorRed, GeckoSymbol.BLOCK)
    FailureKind.QUOTE_EXPIRED, FailureKind.SIGNATURE_EXPIRED, FailureKind.REQUEST_CLOSED -> Triple(SurfaceElevated, TextSecondary, GeckoSymbol.SCHEDULE)
    FailureKind.INSUFFICIENT_FUNDS -> Triple(SurfaceElevated, WarnAmber, GeckoSymbol.ACCOUNT_BALANCE_WALLET)
    FailureKind.OFFLINE, FailureKind.SERVER_UNAVAILABLE -> Triple(WarnContainer, WarnAmber, GeckoSymbol.WIFI_OFF)
    FailureKind.ROUTE_UNAVAILABLE -> Triple(SurfaceElevated, TextSecondary, GeckoSymbol.ALT_ROUTE)
    FailureKind.FEE_CHANGED -> Triple(WarnContainer, WarnAmber, GeckoSymbol.SWAP_HORIZ)
    FailureKind.WALLET_UNAVAILABLE, FailureKind.WALLET_CLOSED, FailureKind.WALLET_NO_RESPONSE, FailureKind.WRONG_NETWORK -> Triple(WarnContainer, WarnAmber, GeckoSymbol.LINK_OFF)
    FailureKind.TX_MISMATCH, FailureKind.CHECK_UNAVAILABLE, FailureKind.FAILED_ONCHAIN -> Triple(ErrorContainer, ErrorRed, GeckoSymbol.GPP_BAD)
    FailureKind.UNSUPPORTED_QR, FailureKind.GENERIC -> Triple(SurfaceElevated, TextSecondary, GeckoSymbol.ERROR_OUTLINE)
    FailureKind.UNKNOWN_STATUS, FailureKind.VERIFY_PENDING, FailureKind.VERIFY_REJECTED -> Triple(WarnContainer, WarnAmber, GeckoSymbol.WARNING)
}
