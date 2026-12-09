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

internal fun shortAddress(a: String) = "${a.take(4)}…${a.takeLast(4)}"

@Composable
internal fun NetworkBadge(network: Network) {
    Text(if (network == Network.MAINNET) "MAINNET" else "DEVNET", color = MaterialTheme.colorScheme.primary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
internal fun Panel(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface, RoundedCornerShape(12.dp)).padding(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { content() }
    }
}

@Composable
internal fun countdown(expiresAtMs: Long): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(expiresAtMs) { while (true) { now = System.currentTimeMillis(); kotlinx.coroutines.delay(1_000) } }
    return ((expiresAtMs - now) / 1000).coerceAtLeast(0)
}

/** Link entry, request summary with options, and the connect prompt. Review and receipt live in [ReviewScreen]. */
@Composable
fun PayScreen(
    stage: PayStage,
    error: String?,
    network: Network,
    payer: String?,
    onSubmit: (String) -> Unit,
    onConnect: () -> Unit,
    onReview: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        NetworkBadge(network)
        Text("Pay with a link", fontSize = 24.sp, fontWeight = FontWeight.Bold)
        when (stage) {
            is PayStage.Input, is PayStage.Resolving -> {
                var text by remember { mutableStateOf("") }
                val busy = stage is PayStage.Resolving
                OutlinedTextField(
                    value = text, onValueChange = { text = it }, label = { Text("Solana Pay link") }, minLines = 2, maxLines = 4, enabled = !busy,
                    supportingText = { Text("Paste a solana: link for a USDC payment") }, modifier = Modifier.fillMaxWidth(),
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Button(onClick = { onSubmit(text) }, enabled = !busy && text.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text(if (busy) "Opening…" else "Continue") }
                OutlinedButton(onClick = onBack, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Back") }
            }
            is PayStage.Request -> {
                val left = countdown(stage.expiresAtMs)
                Text("${ReviewModel.display(stage.request.amountAtomic)} USDC", fontSize = 32.sp, fontWeight = FontWeight.Bold)
                Panel {
                    Text("Merchant", color = TextMuted, fontSize = 12.sp)
                    Text(shortAddress(stage.request.recipient), fontWeight = FontWeight.Medium)
                    stage.request.label?.let { Text(it, color = TextMuted) }
                    if (stage.external) Text("This request did not come from GeckoTap. The merchant is not verified.", color = WarnAmber, fontSize = 12.sp)
                }
                Text(
                    if (left > 0) "Open for %d:%02d. This is GeckoTap's processing deadline, not the merchant's.".format(left / 60, left % 60) else "This request has expired.",
                    color = if (left > 0) TextMuted else WarnAmber, fontSize = 12.sp,
                )
                OptionsList(stage, payer != null)
                stage.optionsNote?.let { Text(it, color = TextMuted, fontSize = 12.sp) }
                stage.attribution?.let { Text(it, color = TextMuted, fontSize = 11.sp) }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (payer == null) {
                    Text("Connect your wallet to pay. Estimates above work without it.", color = TextMuted, fontSize = 12.sp)
                    Button(onClick = onConnect, modifier = Modifier.fillMaxWidth()) { Text("Connect wallet") }
                } else {
                    Button(onClick = onReview, enabled = left > 0, modifier = Modifier.fillMaxWidth()) { Text("Pay ${ReviewModel.display(stage.request.amountAtomic)} USDC") }
                }
                OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("Back") }
            }
            is PayStage.Building -> Text("Preparing and checking the payment…", color = TextMuted)
            else -> Unit
        }
    }
}

@Composable
private fun OptionsList(stage: PayStage.Request, connected: Boolean) {
    val options = stage.options ?: return
    Text("Pay with", fontWeight = FontWeight.SemiBold)
    options.forEach { o ->
        val usable = o.direct && o.eligible
        Panel {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(o.symbol, fontWeight = FontWeight.Medium)
                Text(
                    when {
                        usable -> "Available"
                        o.direct -> "Not enough USDC"
                        o.eligible -> "Coming soon"
                        else -> "Unavailable"
                    },
                    color = if (usable) MaterialTheme.colorScheme.primary else TextMuted, fontSize = 12.sp,
                )
            }
            o.estimatedInput?.let { Text("about $it ${o.symbol} (estimate)", color = TextMuted, fontSize = 12.sp) }
            if (connected) o.balanceAtomic?.let { Text("Balance ${ReviewModel.displayOrZero(it, o.decimals)} ${o.symbol}", color = TextMuted, fontSize = 12.sp) }
            if (!o.eligible && o.reasons.isNotEmpty()) Text(o.reasons.joinToString(", ") { reasonText(it) }, color = WarnAmber, fontSize = 12.sp)
        }
    }
}

private fun reasonText(code: String) = when (code) {
    "INSUFFICIENT_BALANCE_ESTIMATE" -> "balance may be too low"
    "SWAP_MAINNET_ONLY" -> "swaps need Mainnet"
    "SWAP_DISABLED" -> "swaps are off"
    "NO_PRICE" -> "no price available"
    else -> code.lowercase().replace('_', ' ')
}
