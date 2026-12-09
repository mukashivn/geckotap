package com.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.ui.theme.TextMuted
import com.android.ui.theme.WarnAmber

/** Review, signing progress, verified receipt and failure states. */
@Composable
fun ReviewScreen(
    stage: PayStage,
    network: Network,
    onApprove: () -> Unit,
    onCancel: () -> Unit,
    onReview: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.Start,
    ) {
        NetworkBadge(network)
        when (stage) {
            is PayStage.Review -> {
                val d = stage.data
                val left = countdown(d.expiresAtMs)
                Text("Review payment", fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Text("${ReviewModel.display(d.request.amountAtomic)} USDC", fontSize = 32.sp, fontWeight = FontWeight.Bold)
                Panel {
                    Text("To", color = TextMuted, fontSize = 12.sp)
                    Text(d.request.recipient, fontWeight = FontWeight.Medium, fontSize = 13.sp)
                    d.request.label?.let { Text(it, color = TextMuted) }
                    if (d.external) Text("This request did not come from GeckoTap. The merchant is not verified.", color = WarnAmber, fontSize = 12.sp)
                }
                Panel {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text("You pay (maximum)"); Text("${ReviewModel.display(d.terms.amountAtomic)} USDC", fontWeight = FontWeight.SemiBold) }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text("Network fee"); Text("${ReviewModel.lamportsToSol(d.terms.feeLamports)} SOL") }
                    if (d.terms.rentLamports > 0) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text("Merchant account (one time)"); Text("${ReviewModel.lamportsToSol(d.terms.rentLamports)} SOL") }
                        Text("The merchant has no USDC account yet. Your payment creates it and you cover this one-time cost.", color = WarnAmber, fontSize = 12.sp)
                    }
                    Text("The merchant receives exactly ${ReviewModel.display(d.terms.amountAtomic)} USDC.", color = TextMuted, fontSize = 12.sp)
                }
                stage.notice?.let { Text(it, color = WarnAmber, fontSize = 12.sp) }
                Text(
                    if (left > 0) "Valid for %d:%02d".format(left / 60, left % 60) else "This request has expired.",
                    color = if (left > 0) TextMuted else WarnAmber, fontSize = 12.sp,
                )
                Button(onClick = onApprove, enabled = left > 0, modifier = Modifier.fillMaxWidth()) { Text("Approve in wallet") }
                OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
                Text("Cancel only closes this screen. Nothing has been signed.", color = TextMuted, fontSize = 12.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            }
            is PayStage.Working -> {
                Text("Paying", fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Text(stage.message, color = TextMuted)
            }
            is PayStage.Done -> {
                val receipt = stage.receipt
                Text(if (receipt?.commitment == Commitment.FINALIZED) "Payment complete" else "Payment sent", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                Text(stage.message)
                if (receipt != null) Panel {
                    Text("Receipt", color = TextMuted, fontSize = 12.sp)
                    Text("${ReviewModel.display(receipt.merchantCreditAtomic)} USDC credited to the merchant")
                    Text(if (receipt.commitment == Commitment.FINALIZED) "Finalized" else "Confirmed", color = TextMuted)
                    Text("Signature ${shortAddress(receipt.signature)}", color = TextMuted, fontSize = 12.sp)
                    receipt.slot?.let { Text("Slot $it", color = TextMuted, fontSize = 12.sp) }
                }
                Text(stage.explorerUrl, color = TextMuted, fontSize = 11.sp)
                Button(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text("Done") }
            }
            is PayStage.Failed -> {
                Text("Not paid", fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Text(stage.message, color = WarnAmber)
                if (stage.canReview) Button(onClick = onReview, modifier = Modifier.fillMaxWidth()) { Text("Review again") }
                OutlinedButton(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text("Close") }
            }
            else -> Unit
        }
    }
}
