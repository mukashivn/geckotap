package com.android

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.ui.theme.TextMuted
import com.android.ui.theme.WarnAmber
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** Pure QR encoding (no secrets involved: the payload is the public Solana Pay URI). Medium correction keeps modules large. */
fun qrMatrix(text: String): Array<BooleanArray> {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 0))
    return Array(m.height) { y -> BooleanArray(m.width) { x -> m[x, y] } }
}

@Composable
fun QrCode(text: String, modifier: Modifier = Modifier) {
    val matrix = remember(text) { qrMatrix(text) }
    Canvas(modifier = modifier.background(Color.White, RoundedCornerShape(12.dp)).padding(12.dp)) {
        val n = matrix.size
        val cell = size.minDimension / n
        for (y in 0 until n) for (x in 0 until n) if (matrix[y][x]) {
            drawRect(Color.Black, Offset(x * cell, y * cell), Size(cell + 0.5f, cell + 0.5f))
        }
    }
}

private fun short(a: String) = "${a.take(4)}…${a.takeLast(4)}"

private fun shareText(context: Context, uri: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, uri)
    context.startActivity(Intent.createChooser(send, "Share payment request"))
}

@Composable
fun InvoiceQrScreen(
    invoice: ActiveInvoice,
    onCancel: () -> Unit,
    onNew: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(invoice.id) { while (true) { now = System.currentTimeMillis(); kotlinx.coroutines.delay(1_000) } }

    val waiting = invoice.status == InvoiceStatus.OPEN && now < invoice.expiresAtMs
    // Keep the screen awake only while the merchant is waiting for a payment.
    val view = LocalView.current
    DisposableEffect(waiting) {
        view.keepScreenOn = waiting
        onDispose { view.keepScreenOn = false }
    }

    val left = ((invoice.expiresAtMs - now) / 1000).coerceAtLeast(0)
    val (statusText, statusColor) = when (invoice.status) {
        InvoiceStatus.OPEN -> if (waiting) "Waiting for payment" to TextMuted else "Request expired. A payment sent before the deadline may still appear." to WarnAmber
        InvoiceStatus.PENDING -> "Payment seen, checking…" to WarnAmber
        InvoiceStatus.CONFIRMED -> "Payment confirmed. Finalizing…" to MaterialTheme.colorScheme.primary
        InvoiceStatus.FINALIZED -> "Payment finalized" to MaterialTheme.colorScheme.primary
        InvoiceStatus.EXPIRED -> "Request expired. A payment sent before the deadline may still appear." to WarnAmber
    }
    val done = invoice.status == InvoiceStatus.FINALIZED
    val flagged = invoice.receipts.any { it.late || it.duplicate || it.timingUnknown }

    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(if (invoice.network == Network.MAINNET) "MAINNET" else "DEVNET", color = MaterialTheme.colorScheme.primary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        Text("${ReceiveModel.display(invoice.amountAtomic)} USDC", fontSize = 32.sp, fontWeight = FontWeight.Bold)
        Text("to ${short(invoice.recipient)}", color = TextMuted)
        QrCode(invoice.qr, Modifier.size(280.dp))
        Text(statusText, color = statusColor, textAlign = TextAlign.Center, fontWeight = FontWeight.Medium)
        if (waiting) Text("Expires in %d:%02d".format(left / 60, left % 60), color = TextMuted)
        if (flagged) Text("A late, duplicate or untimed payment was detected. It is recorded and needs manual reconciliation; it is not counted as credit.", color = WarnAmber, textAlign = TextAlign.Center)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = { shareText(context, invoice.qr) }, modifier = Modifier.weight(1f)) { Text("Share") }
            if (done) OutlinedButton(onClick = onNew, modifier = Modifier.weight(1f)) { Text("New request") }
            else OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f)) { Text("Stop waiting") }
        }
        if (!done) Text(
            "Stop waiting only closes this screen on your device. It does not revoke the request: a payment can still arrive until it expires.",
            color = TextMuted, fontSize = 12.sp, textAlign = TextAlign.Center,
        )
    }
}
