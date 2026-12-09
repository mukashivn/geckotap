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

private fun short(a: String) = "${a.take(4)}…${a.takeLast(4)}"

@Composable
fun ReceiveScreen(
    connectedWallet: String,
    network: Network,
    busy: Boolean,
    error: String?,
    onCreate: (amount: String, recipient: String, label: String?) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var amount by remember { androidx.compose.runtime.mutableStateOf("") }
    var useOther by remember { androidx.compose.runtime.mutableStateOf(false) }
    var other by remember { androidx.compose.runtime.mutableStateOf("") }
    var confirmed by remember { androidx.compose.runtime.mutableStateOf(false) }
    var label by remember { androidx.compose.runtime.mutableStateOf("") }

    val amountResult = ReceiveModel.parseAmountInput(amount)
    val amountError = when ((amountResult as? ReceiveModel.Amount.Invalid)?.reason) {
        null, ReceiveModel.Amount.Reason.EMPTY -> null
        ReceiveModel.Amount.Reason.TOO_LOW -> "Minimum is 0.01 USDC."
        ReceiveModel.Amount.Reason.TOO_HIGH -> "Maximum is 20 USDC."
        ReceiveModel.Amount.Reason.TOO_MANY_DECIMALS -> "USDC has at most 6 decimals."
        ReceiveModel.Amount.Reason.MALFORMED -> "Use digits and one decimal point, e.g. 0.10."
    }
    val recipient = ReceiveModel.resolveRecipient(connectedWallet, if (useOther) other else null, confirmed)
    val recipientError = when (recipient) {
        ReceiveModel.Recipient.Invalid -> "Not a valid Solana address."
        else -> null
    }
    val canCreate = !busy && amountResult is ReceiveModel.Amount.Valid && recipient is ReceiveModel.Recipient.Ok

    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(if (network == Network.MAINNET) "MAINNET" else "DEVNET", color = MaterialTheme.colorScheme.primary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        Text("Request payment", fontSize = 24.sp, fontWeight = FontWeight.Bold)
        androidx.compose.material3.OutlinedTextField(
            value = amount, onValueChange = { amount = it }, label = { Text("Amount (USDC)") }, singleLine = true,
            isError = amountError != null, supportingText = { Text(amountError ?: "0.01 – 20 USDC, up to 6 decimals") },
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal),
            modifier = Modifier.fillMaxWidth(),
        )
        androidx.compose.material3.OutlinedTextField(
            value = label, onValueChange = { label = it.take(64) }, label = { Text("Label (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        )
        Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface, RoundedCornerShape(12.dp)).padding(14.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Receive to", color = TextMuted, fontSize = 12.sp)
                Text(if (useOther && recipient is ReceiveModel.Recipient.Ok) recipient.address else connectedWallet, fontWeight = FontWeight.Medium)
                if (!useOther) androidx.compose.material3.TextButton(onClick = { useOther = true }) { Text("Use a different address") }
                else {
                    androidx.compose.material3.OutlinedTextField(
                        value = other, onValueChange = { other = it.trim(); confirmed = false }, label = { Text("Other address") }, singleLine = true,
                        isError = recipientError != null, supportingText = recipientError?.let { { Text(it) } }, modifier = Modifier.fillMaxWidth(),
                    )
                    if (recipient is ReceiveModel.Recipient.NeedsConfirmation) {
                        Text("Payments will go to ${short(recipient.address)}, not your connected wallet. Check every character.", color = WarnAmber)
                        OutlinedButton(onClick = { confirmed = true }) { Text("Confirm this address") }
                    }
                    androidx.compose.material3.TextButton(onClick = { useOther = false; other = ""; confirmed = false }) { Text("Use connected wallet") }
                }
            }
        }
        Text(
            "If the receiving address has no USDC account yet, the payer's first payment creates it and the payer covers a one-time cost of about 0.002 SOL.",
            color = TextMuted, fontSize = 12.sp,
        )
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(
            onClick = { (recipient as? ReceiveModel.Recipient.Ok)?.let { onCreate(amount, it.address, label.ifBlank { null }) } },
            enabled = canCreate, modifier = Modifier.fillMaxWidth(),
        ) { Text(if (busy) "Creating…" else "Create QR") }
        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("Back") }
    }
}
