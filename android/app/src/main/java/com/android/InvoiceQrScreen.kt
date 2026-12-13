package com.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.ui.GeckoIcon
import com.android.ui.GeckoSymbol
import com.android.ui.theme.BgPrimary
import com.android.ui.theme.BorderSubtle
import com.android.ui.theme.GeckoGreen
import com.android.ui.theme.GeckoGreenTint
import com.android.ui.theme.GeckoOnGreen
import com.android.ui.theme.SurfaceCard
import com.android.ui.theme.SurfaceElevated
import com.android.ui.theme.TabularFigureStyle
import com.android.ui.theme.TextDisabled
import com.android.ui.theme.TextPrimary
import com.android.ui.theme.TextSecondary
import com.android.ui.theme.WarnAmber
import com.android.ui.theme.WarnContainer
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Pure QR encoding (no secrets involved: the payload is the public Solana Pay URI). Medium correction keeps modules large. */
fun qrMatrix(text: String): Array<BooleanArray> {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 0))
    return Array(m.height) { y -> BooleanArray(m.width) { x -> m[x, y] } }
}

@Composable
fun QrCode(text: String, modifier: Modifier = Modifier) {
    val matrix = remember(text) { qrMatrix(text) }
    Canvas(modifier = modifier.background(Color.White, RoundedCornerShape(16.dp)).padding(16.dp)) {
        val n = matrix.size
        val cell = size.minDimension / n
        for (y in 0 until n) for (x in 0 until n) if (matrix[y][x]) {
            drawRect(Color(0xFF0B0F0E), Offset(x * cell, y * cell), Size(cell + 0.5f, cell + 0.5f))
        }
    }
}

private fun shareText(context: Context, uri: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, uri)
    context.startActivity(Intent.createChooser(send, "Share payment request"))
}

private fun formatClockTime(ms: Long): String =
    SimpleDateFormat("HH:mm", Locale.US).format(Date(ms))

internal fun solscanTxUrl(signature: String, network: Network): String =
    "https://solscan.io/tx/$signature" + if (network == Network.DEVNET) "?cluster=devnet" else ""

/** W18–W1D: Full-screen Invoice QR + live payment verification states (no bottom nav). */
@Composable
fun InvoiceQrScreen(
    invoice: ActiveInvoice,
    onCancel: () -> Unit,
    onNew: () -> Unit,
    onBackToReceive: () -> Unit = onNew,
    onOpenHistory: () -> Unit = onNew,
    onShowQrAgain: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(invoice.id) { while (true) { now = System.currentTimeMillis(); delay(1_000) } }

    val waiting = invoice.status == InvoiceStatus.OPEN && !invoice.cancelledLocally && now < invoice.expiresAtMs
    // Keep the screen awake only while the merchant is actively showing the waiting QR.
    val view = LocalView.current
    DisposableEffect(waiting) {
        view.keepScreenOn = waiting
        onDispose { view.keepScreenOn = false }
    }

    val flagged = invoice.receipts.any { it.late || it.duplicate || it.timingUnknown }
    val amountDisplay = ReceiveModel.display(invoice.amountAtomic)
    val shortId = invoice.id.take(4).uppercase()
    val headerTitle = if (invoice.cancelledLocally || invoice.status == InvoiceStatus.EXPIRED || (invoice.status == InvoiceStatus.OPEN && now >= invoice.expiresAtMs) || flagged) {
        "Payment request"
    } else {
        "Invoice #$shortId"
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(BgPrimary)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        // Top bar (back arrow + title + Mainnet/Devnet pill)
        Row(
            modifier = Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { if (waiting) onCancel() else onBackToReceive() }) {
                    GeckoIcon(GeckoSymbol.ARROW_BACK, TextPrimary, size = 24.dp, contentDescription = "Back")
                }
                Text(headerTitle, color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
            Box(Modifier.padding(end = 8.dp)) { NetworkBadgePill(invoice.network) }
        }

        when {
            // W1D Late / duplicate payment flagged
            flagged -> InvoiceFlaggedContent(invoice, amountDisplay, onDone = onBackToReceive, onOpenHistory = onOpenHistory, context = context, modifier = Modifier.weight(1f))

            // W1C Cancelled locally (not revoked)
            invoice.cancelledLocally -> InvoiceCancelledContent(invoice, onNew = onNew, onBack = onBackToReceive, modifier = Modifier.weight(1f))

            // W1A Paid · Finalized
            invoice.status == InvoiceStatus.FINALIZED -> InvoiceFinalizedContent(invoice, amountDisplay, onNew = onNew, onOpenHistory = onOpenHistory, context = context, modifier = Modifier.weight(1f))

            // W19 Payment detected · confirming
            invoice.status == InvoiceStatus.PENDING || invoice.status == InvoiceStatus.CONFIRMED ->
                InvoiceConfirmingContent(invoice, amountDisplay, onBack = onBackToReceive, modifier = Modifier.weight(1f))

            // Payer pressed Cancel before sending (hint only; invoice stays open and polling continues)
            invoice.showPayerCancelled && now < invoice.expiresAtMs ->
                InvoicePayerCancelledContent(invoice, amountDisplay, onShowQr = onShowQrAgain, onCancelRequest = onCancel, modifier = Modifier.weight(1f))

            // W1B Expired
            invoice.status == InvoiceStatus.EXPIRED || now >= invoice.expiresAtMs ->
                InvoiceExpiredContent(invoice, amountDisplay, onNew = onNew, onBack = onBackToReceive, modifier = Modifier.weight(1f))

            // W18 Waiting for payment
            else -> InvoiceWaitingContent(
                invoice = invoice,
                amountDisplay = amountDisplay,
                secondsLeft = ((invoice.expiresAtMs - now) / 1000).coerceAtLeast(0),
                onShare = { shareText(context, invoice.qr) },
                onCancel = onCancel,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun InvoiceWaitingContent(
    invoice: ActiveInvoice,
    amountDisplay: String,
    secondsLeft: Long,
    onShare: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = "$amountDisplay USDC",
                color = TextPrimary,
                style = TabularFigureStyle,
                fontSize = 38.sp,
                fontWeight = FontWeight.Bold,
            )
            invoice.fiat?.let { f ->
                Text(FiatPricing.priceText(f), color = GeckoGreen, style = TabularFigureStyle, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                Text(FiatPricing.rateText(f), color = TextSecondary, fontSize = 11.sp, textAlign = TextAlign.Center)
            }
            Spacer(Modifier.height(6.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GeckoIcon(GeckoSymbol.SCHEDULE, TextSecondary, size = 18.dp)
                Text(
                    text = "Expires in %02d:%02d".format(secondsLeft / 60, secondsLeft % 60),
                    color = TextSecondary,
                    style = TabularFigureStyle,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
            Spacer(Modifier.height(24.dp))
            QrCode(invoice.qr, Modifier.size(280.dp))
            Spacer(Modifier.height(20.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(8.dp).background(GeckoGreen, CircleShape))
                Text("Waiting for payment…", color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Customer can pay with SOL, USDT, JUP, BONK or USDC. You receive exactly $amountDisplay USDC.",
                color = TextSecondary,
                fontSize = 13.sp,
                lineHeight = 19.sp,
                textAlign = TextAlign.Center,
            )
        }
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = onShare,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                border = BorderStroke(1.dp, BorderSubtle),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    GeckoIcon(GeckoSymbol.SHARE, TextPrimary, size = 18.dp)
                    Text("Share link", color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            TextButton(onClick = onCancel, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                Text("Cancel invoice", color = TextSecondary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun InvoiceConfirmingContent(
    invoice: ActiveInvoice,
    amountDisplay: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val confirmed = invoice.status == InvoiceStatus.CONFIRMED
    Column(modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(Modifier.size(160.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(
                    modifier = Modifier.size(144.dp),
                    color = GeckoGreen,
                    trackColor = SurfaceElevated,
                    strokeWidth = 6.dp,
                )
                GeckoIcon(GeckoSymbol.SCHEDULE, GeckoGreen, size = 44.dp)
            }
            Spacer(Modifier.height(24.dp))
            Text("Payment detected", color = TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(4.dp))
            Text("Confirming on Solana", color = TextSecondary, fontSize = 14.sp, textAlign = TextAlign.Center)
            Spacer(Modifier.height(16.dp))
            Text("$amountDisplay USDC", color = TextPrimary, style = TabularFigureStyle, fontSize = 34.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(24.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = SurfaceCard,
                border = BorderStroke(1.dp, BorderSubtle),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    StepRow("Received", done = true, active = false)
                    StepRow("Confirming", done = confirmed, active = !confirmed)
                    StepRow("Complete", done = false, active = confirmed)
                }
            }
            Spacer(Modifier.height(16.dp))
            Text("Keep this screen open. This takes a few seconds.", color = TextSecondary, fontSize = 13.sp, textAlign = TextAlign.Center)
        }
        Box(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp)) {
            TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                Text("Back to Receive", color = TextSecondary, fontSize = 14.sp)
            }
        }
    }
}

@Composable
private fun StepRow(label: String, done: Boolean, active: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
                when {
                    done -> GeckoIcon(GeckoSymbol.CHECK_CIRCLE, GeckoGreen, size = 22.dp)
                    active -> CircularProgressIndicator(Modifier.size(20.dp), color = GeckoGreen, strokeWidth = 2.dp)
                    else -> GeckoIcon(GeckoSymbol.RADIO_BUTTON_UNCHECKED, TextDisabled, size = 22.dp)
                }
            }
            Text(
                text = label,
                color = if (done || active) TextPrimary else TextDisabled,
                fontSize = 15.sp,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            )
        }
        Text(
            text = when {
                done -> "Done"
                active -> "In progress"
                else -> "Pending"
            },
            color = when {
                done -> GeckoGreen
                active -> TextPrimary
                else -> TextDisabled
            },
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun InvoiceFinalizedContent(
    invoice: ActiveInvoice,
    amountDisplay: String,
    onNew: () -> Unit,
    onOpenHistory: () -> Unit,
    context: Context,
    modifier: Modifier = Modifier,
) {
    val receipt = invoice.receipts.firstOrNull()
    var copiedSig by remember { mutableStateOf(false) }
    var copiedPayer by remember { mutableStateOf(false) }
    LaunchedEffect(copiedSig) { if (copiedSig) { delay(1_600); copiedSig = false } }
    LaunchedEffect(copiedPayer) { if (copiedPayer) { delay(1_600); copiedPayer = false } }

    Column(modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.size(96.dp).background(GeckoGreenTint, CircleShape), contentAlignment = Alignment.Center) {
                GeckoIcon(GeckoSymbol.CHECK_CIRCLE, GeckoGreen, size = 48.dp)
            }
            Spacer(Modifier.height(16.dp))
            Text("Paid", color = TextPrimary, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Text(formatClockTime(receipt?.verifiedAtMs ?: System.currentTimeMillis()), color = TextSecondary, fontSize = 14.sp)
            Spacer(Modifier.height(20.dp))
            Text("$amountDisplay USDC", color = TextPrimary, style = TabularFigureStyle, fontSize = 38.sp, fontWeight = FontWeight.Bold)
            invoice.fiat?.let { f ->
                Text(FiatPricing.priceText(f), color = GeckoGreen, style = TabularFigureStyle, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(24.dp))

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = SurfaceCard,
                border = BorderStroke(1.dp, BorderSubtle),
            ) {
                Column {
                    receipt?.payer?.let { payer ->
                        DetailCopyRow(
                            label = "Payer",
                            value = if (copiedPayer) "Copied" else ShellModel.shortAddress(payer),
                            copied = copiedPayer,
                            onClick = { copyAddressToClipboard(context, payer); copiedPayer = true },
                        )
                        HorizontalDivider(color = BorderSubtle)
                    }
                    // "Paid with" (payer's input token) is payer-only; the merchant sees the exact USDC received above.
                    receipt?.signature?.let { sig ->
                        DetailCopyRow(
                            label = "Signature",
                            value = if (copiedSig) "Copied" else ShellModel.shortAddress(sig),
                            copied = copiedSig,
                            onClick = { copyAddressToClipboard(context, sig); copiedSig = true },
                        )
                        HorizontalDivider(color = BorderSubtle)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(solscanTxUrl(sig, invoice.network)))) }
                                }
                                .padding(16.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("View on Solscan", color = GeckoGreen, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                            GeckoIcon(GeckoSymbol.OPEN_IN_NEW, GeckoGreen, size = 18.dp)
                        }
                    }
                }
            }
        }
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Button(
                onClick = onNew,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
            ) {
                Text("New request", fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
            OutlinedButton(
                onClick = onOpenHistory,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                border = BorderStroke(1.dp, BorderSubtle),
            ) {
                Text("View in History", color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun InvoiceExpiredContent(
    invoice: ActiveInvoice,
    amountDisplay: String,
    onNew: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.alpha(0.25f)) { QrCode(invoice.qr, Modifier.size(160.dp)) }
            Spacer(Modifier.height(14.dp))
            Surface(shape = CircleShape, color = WarnContainer) {
                Text("Expired", color = WarnAmber, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
            }
            Spacer(Modifier.height(14.dp))
            Text("This request expired", color = TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(8.dp))
            Text(
                text = "No payment arrived before ${formatClockTime(invoice.expiresAtMs)}. If the customer pays late, GeckoTap records it and flags it in History.",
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
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    InfoPairRow("Amount", "$amountDisplay USDC")
                    InfoPairRow("Created", formatClockTime(invoice.createdAtMs))
                    InfoPairRow("Expired", formatClockTime(invoice.expiresAtMs))
                }
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onNew,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
            ) { Text("Create new request", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
            TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                Text("Back to Receive", color = TextSecondary, fontSize = 14.sp)
            }
        }
    }
}

@Composable
private fun InvoicePayerCancelledContent(
    invoice: ActiveInvoice,
    amountDisplay: String,
    onShowQr: () -> Unit,
    onCancelRequest: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(Modifier.size(96.dp).background(WarnContainer, CircleShape), contentAlignment = Alignment.Center) {
                GeckoIcon(GeckoSymbol.BLOCK, WarnAmber, size = 46.dp)
            }
            Spacer(Modifier.height(22.dp))
            Text("Payer cancelled", color = TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(8.dp))
            Text("$amountDisplay USDC", color = TextSecondary, style = TabularFigureStyle, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(20.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = SurfaceCard,
                border = BorderStroke(1.dp, WarnAmber),
            ) {
                Text(
                    text = "The customer cancelled before paying. Nothing was paid. The QR stays valid until ${formatClockTime(invoice.expiresAtMs)} and GeckoTap keeps checking, so a payment that still arrives is recorded.",
                    color = TextSecondary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onShowQr,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
            ) { Text("Show QR again", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
            TextButton(onClick = onCancelRequest, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                Text("Cancel request", color = TextSecondary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun InvoiceCancelledContent(
    invoice: ActiveInvoice,
    onNew: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(Modifier.size(96.dp).background(SurfaceElevated, CircleShape), contentAlignment = Alignment.Center) {
                GeckoIcon(GeckoSymbol.BLOCK, TextSecondary, size = 46.dp)
            }
            Spacer(Modifier.height(22.dp))
            Text("Request cancelled on this phone", color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(20.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = SurfaceCard,
                border = BorderStroke(1.dp, WarnAmber),
            ) {
                Text(
                    text = "Cancelling hides the QR here only. Anyone who already has the link can still pay until it expires at ${formatClockTime(invoice.expiresAtMs)}. GeckoTap keeps checking and records any payment.",
                    color = TextSecondary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onNew,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
            ) { Text("Create new request", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
            TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                Text("Back to Receive", color = TextSecondary, fontSize = 14.sp)
            }
        }
    }
}

@Composable
private fun InvoiceFlaggedContent(
    invoice: ActiveInvoice,
    amountDisplay: String,
    onDone: () -> Unit,
    onOpenHistory: () -> Unit,
    context: Context,
    modifier: Modifier = Modifier,
) {
    val receipt = invoice.receipts.firstOrNull { it.late || it.duplicate || it.timingUnknown } ?: invoice.receipts.firstOrNull()
    val hasLate = invoice.receipts.any { it.late || it.timingUnknown }
    val hasDuplicate = invoice.receipts.any { it.duplicate }
    var copiedSig by remember { mutableStateOf(false) }
    LaunchedEffect(copiedSig) { if (copiedSig) { delay(1_600); copiedSig = false } }

    Column(modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.size(96.dp).background(WarnContainer, CircleShape), contentAlignment = Alignment.Center) {
                GeckoIcon(GeckoSymbol.PRIORITY_HIGH, WarnAmber, size = 44.dp)
            }
            Spacer(Modifier.height(16.dp))
            Text(
                text = if (hasDuplicate) "Duplicate payment detected" else "Payment received after expiry",
                color = TextPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (hasLate) Surface(shape = CircleShape, color = WarnContainer) {
                    Text("Late", color = WarnAmber, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
                }
                if (hasDuplicate) Surface(shape = CircleShape, color = WarnContainer) {
                    Text("Duplicate", color = WarnAmber, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(
                text = "A late, duplicate, or untimed payment was recorded separately and flagged in History. Check your wallet and reconcile before counting it.",
                color = TextSecondary,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(20.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = SurfaceCard,
                border = BorderStroke(1.dp, BorderSubtle),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    InfoPairRow("Amount", "$amountDisplay USDC")
                    receipt?.payer?.let { payer ->
                        InfoPairRow("Payer", ShellModel.shortAddress(payer))
                        TextButton(onClick = { copyAddressToClipboard(context, payer) }) {
                            Text("Copy payer address")
                        }
                    }
                    receipt?.signature?.let { sig ->
                        DetailKeyValueRow(
                            label = "Signature",
                            value = if (copiedSig) "Copied" else ShellModel.shortAddress(sig),
                            valueColor = if (copiedSig) GeckoGreen else TextPrimary,
                            valueFontWeight = FontWeight.Normal,
                            trailingIcon = if (copiedSig) GeckoSymbol.CHECK else GeckoSymbol.CONTENT_COPY,
                            trailingTint = if (copiedSig) GeckoGreen else TextSecondary,
                            onClick = { copyAddressToClipboard(context, sig); copiedSig = true },
                        )
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(solscanTxUrl(sig, invoice.network)))) }
                            },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("View on Solscan", color = GeckoGreen, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                            GeckoIcon(GeckoSymbol.OPEN_IN_NEW, GeckoGreen, size = 18.dp)
                        }
                    }
                    receipt?.let { InfoPairRow("Received", formatClockTime(it.verifiedAtMs)) }
                }
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = onDone,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
            ) { Text("Done", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
            OutlinedButton(
                onClick = onOpenHistory,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                border = BorderStroke(1.dp, BorderSubtle),
            ) { Text("View in History", color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
        }
    }
}

@Composable
private fun DetailCopyRow(label: String, value: String, copied: Boolean, onClick: () -> Unit) =
    DetailKeyValueRow(
        label = label,
        value = value,
        modifier = Modifier.padding(16.dp),
        valueColor = if (copied) GeckoGreen else TextPrimary,
        trailingIcon = if (copied) GeckoSymbol.CHECK else GeckoSymbol.CONTENT_COPY,
        trailingTint = if (copied) GeckoGreen else TextSecondary,
        onClick = onClick,
    )

@Composable
private fun InfoPairRow(label: String, value: String) =
    DetailKeyValueRow(label = label, value = value, valueFontWeight = FontWeight.SemiBold)
