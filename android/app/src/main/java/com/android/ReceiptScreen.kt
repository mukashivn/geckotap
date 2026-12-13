package com.android

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.android.ui.GeckoIcon
import com.android.ui.GeckoSymbol
import com.android.ui.theme.BgPrimary
import com.android.ui.theme.BorderSubtle
import com.android.ui.theme.ErrorContainer
import com.android.ui.theme.ErrorRed
import com.android.ui.theme.GeckoGreen
import com.android.ui.theme.GeckoGreenTint
import com.android.ui.theme.GeckoOnGreen
import com.android.ui.theme.SurfaceCard
import com.android.ui.theme.SurfaceElevated
import com.android.ui.theme.TabularFigureStyle
import com.android.ui.theme.TextPrimary
import com.android.ui.theme.TextSecondary
import com.android.ui.theme.WarnAmber
import com.android.ui.theme.WarnContainer
import kotlinx.coroutines.delay
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

/** W44–W46: Full-screen Receipt detail (W44), flagged late/duplicate state (W45), and shareable PNG card (W46). */
@Composable
fun ReceiptScreen(
    entry: HistoryModel.HistoryEntry,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onRefreshReceipt: (suspend () -> Unit)? = null,
) {
    val context = LocalContext.current
    var showSharePreview by remember { mutableStateOf(false) }

    if (showSharePreview) {
        ShareReceiptPreviewScreen(
            shareable = remember(entry) { HistoryModel.toShareableReceipt(entry) },
            onBack = { showSharePreview = false },
            modifier = modifier,
        )
        return
    }

    val inv = entry.invoice
    val receipt = entry.primaryReceipt
    val attempt = entry.latestAttempt
    val flagged = entry.flags.isNotEmpty()
    val amountDisplay = HistoryModel.exactUsdcText(receipt?.merchantCreditAtomic ?: inv.amountAtomic)

    LaunchedEffect(inv.id, receipt?.signature) {
        if (ReceiveModel.needsEnrichment(receipt)) {
            onRefreshReceipt?.invoke()
        }
    }

    var copiedTo by remember { mutableStateOf(false) }
    var copiedPayer by remember { mutableStateOf(false) }
    var copiedSig by remember { mutableStateOf(false) }
    LaunchedEffect(copiedTo) { if (copiedTo) { delay(1_600); copiedTo = false } }
    LaunchedEffect(copiedPayer) { if (copiedPayer) { delay(1_600); copiedPayer = false } }
    LaunchedEffect(copiedSig) { if (copiedSig) { delay(1_600); copiedSig = false } }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(BgPrimary)
            .navigationBarsPadding(),
    ) {
        TopFlowBar(title = "Receipt", network = inv.network, useCloseIcon = false, onBack = onBack)

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Hero icon + status pills + full-precision USDC amount
            val hero = HistoryModel.receiptHero(entry.status, entry.flags)
            val (heroBg, heroTint) = when (hero.tone) {
                HistoryModel.HeroTone.SUCCESS -> GeckoGreenTint to GeckoGreen
                HistoryModel.HeroTone.WARN -> WarnContainer to WarnAmber
                HistoryModel.HeroTone.ERROR -> ErrorContainer to ErrorRed
                HistoryModel.HeroTone.NEUTRAL -> SurfaceElevated to TextSecondary
            }
            val heroSymbol = when (hero.kind) {
                HistoryModel.HeroKind.FINALIZED -> GeckoSymbol.CHECK_CIRCLE
                HistoryModel.HeroKind.CONFIRMED -> GeckoSymbol.TASK_ALT
                HistoryModel.HeroKind.PENDING -> GeckoSymbol.SCHEDULE
                HistoryModel.HeroKind.EXPIRED -> GeckoSymbol.BLOCK
                HistoryModel.HeroKind.FAILED -> GeckoSymbol.ERROR
                HistoryModel.HeroKind.FLAGGED -> GeckoSymbol.PRIORITY_HIGH
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    modifier = Modifier.size(72.dp).background(heroBg, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    GeckoIcon(
                        symbol = heroSymbol,
                        tint = heroTint,
                        size = 36.dp,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatusPill(entry.status)
                    entry.flags.forEach { StatusPill(it) }
                }
                Text(
                    text = amountDisplay,
                    color = TextPrimary,
                    style = TabularFigureStyle,
                    fontSize = 36.sp,
                    fontWeight = FontWeight.Bold,
                )
                inv.fiat?.let { f ->
                    Text(FiatPricing.priceText(f), color = GeckoGreen, style = TabularFigureStyle, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Text(FiatPricing.rateText(f), color = TextSecondary, fontSize = 11.sp, textAlign = TextAlign.Center)
                }
            }

            // W45 Flagged notice
            if (flagged) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = WarnContainer,
                    border = BorderStroke(1.dp, WarnAmber.copy(alpha = 0.55f)),
                ) {
                    Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        GeckoIcon(GeckoSymbol.SCHEDULE, WarnAmber, size = 20.dp)
                        Text(
                            text = when {
                                receipt?.timingUnknown == true -> "We could not confirm when this payment arrived."
                                receipt?.duplicate == true -> "A second payment for this request was recorded separately. Reconcile manually."
                                else -> "Received after the request expired at ${HistoryModel.formatLocalTime(inv.expiresAtMs)}."
                            },
                            color = TextPrimary,
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                        )
                    }
                }
            }

            // Actual settled receipt details (separate from estimates; unavailable kept null/unshown)
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = SurfaceCard,
                border = BorderStroke(1.dp, BorderSubtle),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Payment details", color = TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.6.sp)
                    ReceiptCopyRow(
                        label = "Paid to",
                        value = if (copiedTo) "Copied" else ShellModel.shortAddress(inv.recipient),
                        copied = copiedTo,
                        onClick = { copyAddressToClipboard(context, inv.recipient); copiedTo = true },
                    )
                    receipt?.payer?.let { payer ->
                        HorizontalDivider(color = BorderSubtle)
                        ReceiptCopyRow(
                            label = "Paid by",
                            value = if (copiedPayer) "Copied" else ShellModel.shortAddress(payer),
                            copied = copiedPayer,
                            onClick = { copyAddressToClipboard(context, payer); copiedPayer = true },
                        )
                    }
                    // Payer-only detail: the merchant receives exact USDC; the payer's input token is not merchant information.
                    if (inv.direction == Direction.PAID) HistoryModel.paidWithText(receipt?.debitAtomic, receipt?.debitMint, inv.network)?.let { paidWith ->
                        HorizontalDivider(color = BorderSubtle)
                        ReceiptValueRow("Paid with", paidWith)
                    }
                    receipt?.chainFeeLamports?.let { feeLamports ->
                        HorizontalDivider(color = BorderSubtle)
                        ReceiptValueRow(
                            label = "Network fee",
                            value = "${ReviewModel.lamportsToSol(feeLamports)} SOL",
                        )
                    }
                    HorizontalDivider(color = BorderSubtle)
                    ReceiptValueRow("Reference", "Invoice #${inv.reference.take(6)}")
                    receipt?.signature?.let { sig ->
                        HorizontalDivider(color = BorderSubtle)
                        ReceiptCopyRow(
                            label = "Tx signature",
                            value = if (copiedSig) "Copied" else ShellModel.shortAddress(sig),
                            copied = copiedSig,
                            onClick = { copyAddressToClipboard(context, sig); copiedSig = true },
                        )
                    }
                    HorizontalDivider(color = BorderSubtle)
                    ReceiptValueRow("Timestamp", HistoryModel.formatUtcTimestamp(entry.timestampMs))
                    receipt?.signature?.let { sig ->
                        HorizontalDivider(color = BorderSubtle)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(solscanTxUrl(sig, inv.network)))) }
                                }
                                .padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("View on Solscan", color = GeckoGreen, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                            GeckoIcon(GeckoSymbol.OPEN_IN_NEW, GeckoGreen, size = 18.dp)
                        }
                    }
                }
            }

            // Quoted estimate shown ONLY in a separate card if an attempt exists (T028: display actuals separately from estimates)
            if (attempt?.estimatedInAtomic != null) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = SurfaceCard,
                    border = BorderStroke(1.dp, BorderSubtle),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Estimate before you paid", color = TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.6.sp)
                        val sym = HistoryModel.tokenSymbolForMint(attempt.inputMint, inv.network)
                        ReceiptValueRow("Quoted input", "${ReviewModel.displayOrZero(attempt.estimatedInAtomic, attempt.inputDecimals)} $sym")
                        attempt.feeLamports?.let { ReceiptValueRow("Quoted fee", "${ReviewModel.lamportsToSol(it)} SOL") }
                    }
                }
            }
        }

        Box(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp)) {
            OutlinedButton(
                onClick = { showSharePreview = true },
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                border = BorderStroke(1.dp, BorderSubtle),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    GeckoIcon(GeckoSymbol.SHARE, TextPrimary, size = 18.dp)
                    Text("Share receipt", color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

/** W46: Light-paper shareable receipt preview + image share intent (PNG via FileProvider). */
@Composable
private fun ShareReceiptPreviewScreen(
    shareable: HistoryModel.ShareableReceipt,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val bitmap = remember(shareable) { renderShareReceiptBitmap(shareable) }

    Column(
        modifier = modifier.fillMaxSize().background(BgPrimary).navigationBarsPadding(),
    ) {
        TopFlowBar(
            title = "Share receipt",
            network = if (shareable.networkLabel == "Mainnet") Network.MAINNET else Network.DEVNET,
            useCloseIcon = false,
            onBack = onBack,
        )
        Box(
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = Color(0xFFEAF2EE),
                shadowElevation = 8.dp,
            ) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = "Shareable payment receipt",
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = { shareReceiptPng(context, bitmap) },
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    GeckoIcon(GeckoSymbol.SHARE, GeckoOnGreen, size = 18.dp)
                    Text("Share image", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
            }
            TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth().height(44.dp)) {
                Text("Cancel", color = TextSecondary, fontSize = 14.sp)
            }
        }
    }
}

/** Renders clean, high-contrast 820px-wide paper receipt bitmap containing allowlisted public fields + optional explorer QR. */
internal fun renderShareReceiptBitmap(shareable: HistoryModel.ShareableReceipt): Bitmap {
    val w = 820
    val rows = shareable.publicRows()
    val qrMatrix = shareable.explorerUrl?.let { runCatching { qrMatrix(it) }.getOrNull() }
    val h = 460 + rows.size * 58 + if (qrMatrix != null) 250 else 30

    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val c = android.graphics.Canvas(bmp)
    val ink = android.graphics.Color.parseColor("#0B0F0E")
    val muted = android.graphics.Color.parseColor("#47544E")
    val paper = android.graphics.Color.parseColor("#EAF2EE")
    val dividerCol = android.graphics.Color.parseColor("#C2CEC8")
    val green = android.graphics.Color.parseColor("#2A7B00")
    val greenBg = android.graphics.Color.parseColor("#D4F4BF")

    c.drawColor(paper)

    val pTitle = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ink; textSize = 32f; typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    val pSub = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = muted; textSize = 22f }
    val pAmt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ink; textSize = 58f; textAlign = Paint.Align.CENTER; typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    val pLabel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = muted; textSize = 24f }
    val pVal = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ink; textSize = 24f; textAlign = Paint.Align.RIGHT; typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    val pLine = Paint().apply { color = dividerCol; strokeWidth = 2f }
    val pPillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = greenBg }
    val pPillText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = green; textSize = 22f; textAlign = Paint.Align.CENTER; typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    // Header
    c.drawText("GeckoTap", 56f, 84f, pTitle)
    c.drawText("Payment receipt", 56f, 114f, pSub)

    val pillText = (listOf(shareable.statusLabel) + shareable.flagLabels).joinToString(" · ")
    val pillW = pPillText.measureText(pillText) + 44f
    c.drawRoundRect(RectF(w - 56f - pillW, 56f, w - 56f, 100f), 22f, 22f, pPillBg)
    c.drawText(pillText, w - 56f - pillW / 2f, 86f, pPillText)

    // Amount
    c.drawText(shareable.amountUsdcText, w / 2f, 214f, pAmt)
    var y = 264f
    c.drawLine(56f, y, w - 56f, y, pLine)
    y += 52f

    for ((k, v) in rows) {
        c.drawText(k, 56f, y, pLabel)
        c.drawText(v, w - 56f, y, pVal)
        y += 58f
    }

    if (qrMatrix != null) {
        y += 12f
        c.drawLine(56f, y, w - 56f, y, pLine)
        y += 30f
        val qrSize = 160f
        val qrLeft = (w - qrSize) / 2f
        val n = qrMatrix.size
        val cell = qrSize / n
        val pDark = Paint().apply { color = ink }
        for (ry in 0 until n) for (rx in 0 until n) if (qrMatrix[ry][rx]) {
            c.drawRect(qrLeft + rx * cell, y + ry * cell, qrLeft + (rx + 1) * cell + 0.5f, y + (ry + 1) * cell + 0.5f, pDark)
        }
        y += qrSize + 36f
        val pCaption = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = muted; textSize = 20f; textAlign = Paint.Align.CENTER }
        c.drawText("Scan to view on Solscan", w / 2f, y, pCaption)
        y += 34f
    }

    val pFoot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = muted; textSize = 20f; textAlign = Paint.Align.CENTER }
    c.drawText("Verified on Solana · geckotap", w / 2f, h - 32f, pFoot)
    return bmp
}

private fun shareReceiptPng(context: Context, bmp: Bitmap) {
    val dir = File(context.cacheDir, "shared").apply { mkdirs() }
    val out = File(dir, "geckotap_receipt.png")
    FileOutputStream(out).use { fos -> bmp.compress(Bitmap.CompressFormat.PNG, 100, fos) }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", out)
    val intent = Intent(Intent.ACTION_SEND)
        .setType("image/png")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(intent, "Share receipt"))
}

@Composable
private fun ReceiptCopyRow(label: String, value: String, copied: Boolean, onClick: () -> Unit) =
    DetailKeyValueRow(
        label = label,
        value = value,
        valueColor = if (copied) GeckoGreen else TextPrimary,
        trailingIcon = if (copied) GeckoSymbol.CHECK else GeckoSymbol.CONTENT_COPY,
        trailingTint = if (copied) GeckoGreen else TextSecondary,
        onClick = onClick,
    )

@Composable
private fun ReceiptValueRow(label: String, value: String) =
    DetailKeyValueRow(label = label, value = value)
