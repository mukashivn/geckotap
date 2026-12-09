package com.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.ui.theme.TextMuted
import com.android.ui.theme.WarnAmber

/**
 * Failure and waiting states (FR-016, FR-017). Actions are pinned to the bottom so they stay reachable; the first action is
 * primary. Waiting states never offer a new payment: only a read-only check or closing the screen.
 */
@Composable
fun PaymentStatusScreen(
    view: StatusView,
    network: Network,
    explorerUrl: String?,
    onAction: (StatusAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(
            modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            horizontalAlignment = Alignment.Start,
        ) {
            NetworkBadge(network)
            Text(view.title, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Text(view.message, color = if (view.doNotPayAgain) WarnAmber else TextMuted)
            if (view.doNotPayAgain) Text("Do not pay again", color = WarnAmber, fontWeight = FontWeight.SemiBold)
            explorerUrl?.let { Text(it, color = TextMuted, fontSize = 11.sp) }
        }
        view.actions.forEachIndexed { i, action ->
            if (i == 0 && action != StatusAction.CLOSE) Button(onClick = { onAction(action) }, modifier = Modifier.fillMaxWidth()) { Text(action.label) }
            else OutlinedButton(onClick = { onAction(action) }, modifier = Modifier.fillMaxWidth()) { Text(action.label) }
        }
    }
}
