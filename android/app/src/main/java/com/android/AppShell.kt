package com.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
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
import com.android.ui.theme.InterFontFamily
import com.android.ui.theme.SurfaceCard
import com.android.ui.theme.SurfaceElevated
import com.android.ui.theme.TabularFigureStyle
import com.android.ui.theme.TextDisabled
import com.android.ui.theme.TextPrimary
import com.android.ui.theme.TextSecondary
import com.android.ui.theme.WarnAmber
import com.android.ui.theme.WarnContainer
import kotlinx.coroutines.delay
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Curved-shoulder notched floating nav shape matching W21 `9223f63c` (SVG `viewBox="0 0 388 68"`).
 * Corners 28dp; smooth cubic shoulders drop into a 38.5dp radial cradle centered on the top edge.
 */
fun notchedNavShape(density: Density): Shape = with(density) {
    GenericShape { size, _ ->
        val w = size.width
        val h = size.height
        val cx = w / 2f
        val corner = 28.dp.toPx().coerceAtMost(minOf(h / 2f, w / 4f))
        val sStart = 54.dp.toPx()
        val sCtrl1 = 43.dp.toPx()
        val sCtrl2X = 39.dp.toPx()
        val sCtrl2Y = 6.dp.toPx()
        val cradleX = 35.dp.toPx()
        val cradleY = 16.dp.toPx()
        val cradleR = hypot(cradleX, cradleY)
        val startAngle = Math.toDegrees(atan2(cradleY.toDouble(), (-cradleX).toDouble())).toFloat()
        val endAngle = Math.toDegrees(atan2(cradleY.toDouble(), cradleX.toDouble())).toFloat()

        moveTo(corner, 0f)
        lineTo(cx - sStart, 0f)
        cubicTo(cx - sCtrl1, 0f, cx - sCtrl2X, sCtrl2Y, cx - cradleX, cradleY)
        arcTo(
            rect = Rect(cx - cradleR, -cradleR, cx + cradleR, cradleR),
            startAngleDegrees = startAngle,
            sweepAngleDegrees = endAngle - startAngle, // negative = sweeps down through 90 deg
            forceMoveTo = false,
        )
        cubicTo(cx + sCtrl2X, sCtrl2Y, cx + sCtrl1, 0f, cx + sStart, 0f)
        lineTo(w - corner, 0f)
        arcTo(Rect(w - 2 * corner, 0f, w, 2 * corner), -90f, 90f, false)
        lineTo(w, h - corner)
        arcTo(Rect(w - 2 * corner, h - 2 * corner, w, h), 0f, 90f, false)
        lineTo(corner, h)
        arcTo(Rect(0f, h - 2 * corner, 2 * corner, h), 90f, 90f, false)
        lineTo(0f, corner)
        arcTo(Rect(0f, 0f, 2 * corner, 2 * corner), 180f, 90f, false)
        close()
    }
}

private fun AppTab.symbol(): GeckoSymbol = when (this) {
    AppTab.RECEIVE -> GeckoSymbol.STOREFRONT
    AppTab.HISTORY -> GeckoSymbol.RECEIPT_LONG
    AppTab.SCAN -> GeckoSymbol.QR_CODE_SCANNER
    AppTab.SETTINGS -> GeckoSymbol.SETTINGS
    AppTab.WALLET -> GeckoSymbol.ACCOUNT_BALANCE_WALLET
}

/** K01: Unified top bar for root screens — title on left, network badge + wallet chip on right. */
@Composable
fun RootTopBar(
    title: String,
    network: Network,
    walletAddress: String?,
    onWalletChipClick: () -> Unit,
    onAddressCopied: (() -> Unit)? = null,
    /** When set, tapping the connected-address chip calls this (Receive: address sheet) instead of copying. */
    onAddressChipClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var showCopied by remember { mutableStateOf(false) }
    LaunchedEffect(showCopied) { if (showCopied) { delay(1_600); showCopied = false } }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .height(56.dp)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            color = TextPrimary,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NetworkBadgePill(network)
            if (walletAddress != null) {
                Surface(
                    shape = CircleShape,
                    color = SurfaceCard,
                    border = BorderStroke(1.dp, BorderSubtle),
                    modifier = Modifier.clip(CircleShape).clickable(role = Role.Button) {
                        if (onAddressChipClick != null) onAddressChipClick() else {
                            copyAddressToClipboard(context, walletAddress)
                            showCopied = true
                            onAddressCopied?.invoke()
                        }
                    },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (showCopied) "Copied" else ShellModel.shortAddress(walletAddress),
                            color = if (showCopied) GeckoGreen else TextPrimary,
                            style = TabularFigureStyle,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        GeckoIcon(
                            symbol = if (showCopied) GeckoSymbol.CHECK else if (onAddressChipClick != null) GeckoSymbol.EXPAND_MORE else GeckoSymbol.CONTENT_COPY,
                            tint = if (showCopied) GeckoGreen else TextSecondary,
                            size = 14.dp,
                        )
                    }
                }
            } else {
                Surface(
                    shape = CircleShape,
                    color = Color.Transparent,
                    border = BorderStroke(1.dp, BorderSubtle),
                    modifier = Modifier.clip(CircleShape).clickable(role = Role.Button, onClick = onWalletChipClick),
                ) {
                    Text(
                        text = "Not connected",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
fun NetworkBadgePill(network: Network, modifier: Modifier = Modifier) {
    val mainnet = network == Network.MAINNET
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = SurfaceCard,
        border = BorderStroke(1.dp, BorderSubtle),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(8.dp).background(if (mainnet) GeckoGreen else WarnAmber, CircleShape))
            Text(
                text = if (mainnet) "Mainnet" else "Devnet",
                color = TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

/** K02: Floating rounded bottom bar (68dp, 28dp corners) with curved-shoulder notch + raised 64dp Scan CTA. */
@Composable
fun AppBottomBar(selected: AppTab, onSelect: (AppTab) -> Unit, modifier: Modifier = Modifier) {
    val density = androidx.compose.ui.platform.LocalDensity.current
    val navShape = remember(density) { notchedNavShape(density) }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
            .height(100.dp),
    ) {
        // Floating notched bar aligned to bottom (68dp high; center notch wraps lower half of Scan).
        Surface(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(68.dp)
                .shadow(16.dp, navShape, clip = false),
            shape = navShape,
            color = SurfaceCard,
        ) {
            Row(
                modifier = Modifier.fillMaxSize().padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    ShellModel.leftTabs.forEach { tab ->
                        NavTabItem(
                            tab = tab,
                            active = selected == tab,
                            onClick = { onSelect(tab) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                Spacer(Modifier.width(76.dp))
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    ShellModel.rightTabs.forEach { tab ->
                        NavTabItem(
                            tab = tab,
                            active = selected == tab,
                            onClick = { onSelect(tab) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        // Raised circular center Scan button (64dp); its vertical center rests on the bar's top edge.
        val scanActive = selected == AppTab.SCAN
        Surface(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .size(64.dp)
                .shadow(12.dp, CircleShape, clip = false)
                .then(if (scanActive) Modifier.border(2.5.dp, GeckoMint, CircleShape) else Modifier)
                .clip(CircleShape)
                .clickable(role = Role.Tab) { onSelect(AppTab.SCAN) },
            shape = CircleShape,
            color = GeckoGreen,
        ) {
            Box(contentAlignment = Alignment.Center) {
                GeckoIcon(GeckoSymbol.QR_CODE_SCANNER, GeckoOnGreen, size = 28.dp, contentDescription = "Scan QR")
            }
        }
    }
}

@Composable
private fun NavTabItem(tab: AppTab, active: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val tint = if (active) GeckoGreen else TextDisabled
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 2.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        GeckoIcon(tab.symbol(), tint, size = 24.dp)
        Text(
            text = ShellModel.label(tab),
            color = tint,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            lineHeight = 12.sp,
            maxLines = 1,
            softWrap = false,
        )
        Box(Modifier.size(4.dp).background(if (active) GeckoGreen else Color.Transparent, CircleShape))
    }
}

/** W02: Lazy connect prompt shown only when Receive (Create QR) or Pay needs a wallet. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectPromptSheet(
    reason: ConnectReason,
    onConnect: () -> Unit,
    onDismiss: () -> Unit,
) {
    val copy = ShellModel.connectPromptCopy(reason)
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = SurfaceCard,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.size(72.dp).background(SurfaceElevated, CircleShape), contentAlignment = Alignment.Center) {
                GeckoIcon(GeckoSymbol.ACCOUNT_BALANCE_WALLET, GeckoGreen, size = 32.dp)
            }
            Spacer(Modifier.height(20.dp))
            Text(copy.title, color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(10.dp))
            Text(copy.body, color = TextSecondary, fontSize = 14.sp, lineHeight = 20.sp, textAlign = TextAlign.Center)
            Spacer(Modifier.height(28.dp))
            Button(
                onClick = onConnect,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
            ) {
                Text("Connect wallet", fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(8.dp))
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(28.dp),
            ) {
                Text("Not now", color = TextSecondary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            }
            Spacer(Modifier.height(12.dp))
            Text(
                text = "Works with Phantom, Solflare and other Solana wallets.",
                color = TextSecondary,
                fontSize = 12.sp,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** W03: Connecting sheet while waiting for MWA approval. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectingSheet(onCancel: () -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onCancel,
        sheetState = sheetState,
        containerColor = SurfaceCard,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.size(72.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(
                    modifier = Modifier.size(72.dp),
                    color = GeckoGreen,
                    trackColor = BorderSubtle,
                    strokeWidth = 2.5.dp,
                )
                Box(Modifier.size(56.dp).background(SurfaceElevated, CircleShape), contentAlignment = Alignment.Center) {
                    GeckoIcon(GeckoSymbol.ACCOUNT_BALANCE_WALLET, GeckoGreen, size = 28.dp)
                }
            }
            Spacer(Modifier.height(20.dp))
            Text("Waiting for your wallet", color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(10.dp))
            Text(
                "Approve the connection in your wallet app. Nothing is shared until you approve.",
                color = TextSecondary,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(24.dp))
            TextButton(
                onClick = onCancel,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
            ) {
                Text("Cancel", color = TextSecondary, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

/** W04–W07: Modal bottom sheets for declined, no-wallet-app, cancelled, or unreachable connection. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectFailureSheet(
    failure: ShellModel.ConnectFailure,
    onRetry: () -> Unit,
    onInstall: () -> Unit,
    onDismiss: () -> Unit,
) {
    val (containerColor, iconTint, symbol) = when (failure.kind) {
        ShellModel.ConnectFailureKind.DECLINED -> Triple(ErrorContainer, ErrorRed, GeckoSymbol.CLOSE)
        ShellModel.ConnectFailureKind.NO_WALLET -> Triple(WarnContainer, WarnAmber, GeckoSymbol.ACCOUNT_BALANCE_WALLET)
        ShellModel.ConnectFailureKind.CANCELLED -> Triple(SurfaceElevated, TextSecondary, GeckoSymbol.CANCEL)
        ShellModel.ConnectFailureKind.UNREACHABLE -> Triple(WarnContainer, WarnAmber, GeckoSymbol.LINK_OFF)
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = SurfaceCard,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.size(72.dp), contentAlignment = Alignment.Center) {
                Box(Modifier.size(72.dp).background(containerColor, CircleShape), contentAlignment = Alignment.Center) {
                    GeckoIcon(symbol, iconTint, size = 34.dp)
                }
                if (failure.kind == ShellModel.ConnectFailureKind.NO_WALLET) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .offset(x = 2.dp, y = 2.dp)
                            .size(24.dp)
                            .background(SurfaceCard, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        GeckoIcon(GeckoSymbol.WARNING, WarnAmber, size = 18.dp)
                    }
                }
            }
            Spacer(Modifier.height(20.dp))
            Text(failure.title, color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(10.dp))
            Text(failure.message, color = TextSecondary, fontSize = 14.sp, lineHeight = 20.sp, textAlign = TextAlign.Center)
            Spacer(Modifier.height(28.dp))
            Button(
                onClick = if (failure.installNeeded) onInstall else onRetry,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (failure.installNeeded) "Get a wallet" else "Try again", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    if (failure.installNeeded) GeckoIcon(GeckoSymbol.OPEN_IN_NEW, GeckoOnGreen, size = 18.dp)
                }
            }
            Spacer(Modifier.height(8.dp))
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(28.dp),
            ) {
                Text("Not now", color = TextSecondary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

internal fun copyAddressToClipboard(context: Context, address: String) {
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
        .setPrimaryClip(ClipData.newPlainText("Wallet address", address))
}

/** Address row with copy action. Full address stays readable without silent truncation. */
@Composable
fun CopyableAddress(address: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(2_000); copied = false } }
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(SurfaceElevated)
            .clickable(role = Role.Button) {
                copyAddressToClipboard(context, address)
                copied = true
            }
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(address, modifier = Modifier.weight(1f), fontSize = 13.sp, color = TextPrimary)
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            GeckoIcon(if (copied) GeckoSymbol.CHECK else GeckoSymbol.CONTENT_COPY, GeckoGreen, size = 20.dp)
            Text(if (copied) "Copied" else "Copy", color = GeckoGreen, fontSize = 10.sp)
        }
    }
}

/** Aligned two-column key/value row with shared Inter metrics so keys and values line up cleanly. */
@Composable
fun DetailKeyValueRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = TextPrimary,
    valueFontWeight: FontWeight = FontWeight.Medium,
    trailingIcon: GeckoSymbol? = null,
    trailingTint: Color = TextSecondary,
    onClick: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .then(modifier),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = TextSecondary,
            style = TextStyle(fontFamily = InterFontFamily, fontSize = 14.sp, lineHeight = 20.sp),
        )
        Row(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = value,
                color = valueColor,
                style = TabularFigureStyle.copy(fontSize = 14.sp, lineHeight = 20.sp),
                fontWeight = valueFontWeight,
                textAlign = TextAlign.End,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (trailingIcon != null) {
                GeckoIcon(trailingIcon, trailingTint, size = 16.dp)
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) = Text(
    text.uppercase(),
    color = TextSecondary,
    fontSize = 11.sp,
    fontWeight = FontWeight.SemiBold,
    letterSpacing = 1.sp,
)
