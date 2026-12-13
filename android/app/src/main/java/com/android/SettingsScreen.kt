package com.android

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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.ui.GeckoIcon
import com.android.ui.GeckoSymbol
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

/**
 * W51–W54: Settings tab (no wallet section — wallet lives in Wallet tab).
 * Exposes network selector + W53 confirm sheet, default expiry + W54 picker, read-only slippage,
 * USD currency, app version, CoinGecko attribution, licenses, and privacy statement.
 */
@Composable
fun SettingsScreen(
    mainnet: Boolean,
    defaultExpirySeconds: Int,
    busy: Boolean,
    onSelectNetwork: (Network) -> Unit,
    onSelectExpiry: (Int) -> Unit,
    onDeveloperTools: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    pricingCurrency: FiatPricing.Currency = FiatPricing.Currency.USD,
    onSelectPricingCurrency: (FiatPricing.Currency) -> Unit = {},
) {
    var showNetworkSheet by remember { mutableStateOf(false) }
    var showCurrencySheet by remember { mutableStateOf(false) }
    var showExpirySheet by remember { mutableStateOf(false) }
    var showSlippageInfo by remember { mutableStateOf(false) }
    var showLicensesDialog by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        // NETWORK
        SettingsSection("NETWORK") {
            SettingsRow(
                label = "Network",
                value = if (mainnet) "Mainnet" else "Devnet",
                trailing = { GeckoIcon(GeckoSymbol.CHEVRON_RIGHT, TextSecondary, size = 20.dp) },
                onClick = if (!busy) ({ showNetworkSheet = true }) else null,
            )
        }

        // PAYMENTS
        SettingsSection("PAYMENTS") {
            SettingsRow(
                label = "Local currency",
                value = pricingCurrency.name,
                trailing = { GeckoIcon(GeckoSymbol.CHEVRON_RIGHT, TextSecondary, size = 20.dp) },
                onClick = { showCurrencySheet = true },
            )
            HorizontalDivider(color = BorderSubtle)
            SettingsRow(
                label = "Default request expiry",
                value = SettingsModel.formatExpiry(defaultExpirySeconds),
                trailing = { GeckoIcon(GeckoSymbol.CHEVRON_RIGHT, TextSecondary, size = 20.dp) },
                onClick = { showExpirySheet = true },
            )
            HorizontalDivider(color = BorderSubtle)
            SettingsRow(
                label = "Slippage limit",
                value = SettingsModel.SLIPPAGE_POLICY_LABEL,
                trailing = { GeckoIcon(GeckoSymbol.INFO, TextSecondary, size = 18.dp) },
                onClick = { showSlippageInfo = !showSlippageInfo },
            )
            if (showSlippageInfo) {
                Text(
                    text = "Maximum swap slippage tolerance is fixed at ${SettingsModel.SLIPPAGE_POLICY_LABEL} (read-only).",
                    color = TextSecondary,
                    fontSize = 12.sp,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                )
            }
        }

        // DISPLAY: removed in 002 (the fiat currency lives in PAYMENTS > Local currency).

        // ABOUT
        SettingsSection("ABOUT") {
            SettingsRow(label = "Version", value = BuildConfig.VERSION_NAME)
            HorizontalDivider(color = BorderSubtle)
            SettingsRow(label = "Market data", value = "Price data by CoinGecko")
            HorizontalDivider(color = BorderSubtle)
            SettingsRow(
                label = "Open-source licenses",
                trailing = { GeckoIcon(GeckoSymbol.CHEVRON_RIGHT, TextSecondary, size = 20.dp) },
                onClick = { showLicensesDialog = true },
            )
            HorizontalDivider(color = BorderSubtle)
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Privacy", color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                Text(SettingsModel.PRIVACY_STATEMENT, color = TextSecondary, fontSize = 12.sp)
            }
        }

        onDeveloperTools?.let { openDev ->
            OutlinedButton(
                onClick = openDev,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(28.dp),
                border = BorderStroke(1.dp, BorderSubtle),
            ) {
                Text("Developer tools (debug build only)", color = TextSecondary, fontSize = 13.sp)
            }
        }
    }

    // W53 Network switch confirm sheet
    if (showNetworkSheet) {
        NetworkSwitchSheet(
            currentNetwork = if (mainnet) Network.MAINNET else Network.DEVNET,
            onConfirm = { chosen ->
                showNetworkSheet = false
                onSelectNetwork(chosen)
            },
            onDismiss = { showNetworkSheet = false },
        )
    }

    // Feature 002: pricing currency picker
    if (showCurrencySheet) {
        PricingCurrencySheet(
            current = pricingCurrency,
            onSave = { c -> showCurrencySheet = false; onSelectPricingCurrency(c) },
            onDismiss = { showCurrencySheet = false },
        )
    }

    // W54 Default request expiry picker sheet
    if (showExpirySheet) {
        ExpiryPickerSheet(
            currentSeconds = defaultExpirySeconds,
            onSave = { seconds ->
                showExpirySheet = false
                onSelectExpiry(seconds)
            },
            onDismiss = { showExpirySheet = false },
        )
    }

    if (showLicensesDialog) {
        AlertDialog(
            onDismissRequest = { showLicensesDialog = false },
            containerColor = SurfaceCard,
            title = { Text("Open-source licenses", color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "AndroidX Compose, CameraX, ZXing Core, Solana Mobile Seeker Connect, Inter Font (SIL OFL 1.1), Material Symbols Outlined (Apache 2.0).",
                    color = TextSecondary,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                )
            },
            confirmButton = {
                TextButton(onClick = { showLicensesDialog = false }) { Text("Close", color = GeckoGreen) }
            },
        )
    }
}

@Composable
private fun SettingsSection(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            color = TextSecondary,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.8.sp,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = SurfaceCard,
            border = BorderStroke(1.dp, BorderSubtle),
        ) {
            Column { content() }
        }
    }
}

@Composable
private fun SettingsRow(
    label: String,
    value: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            value?.let { Text(it, color = TextSecondary, style = TabularFigureStyle, fontSize = 14.sp) }
            trailing?.invoke()
        }
    }
}

/** W53: Network switch confirmation sheet warning that Mainnet uses real funds and history/requests stay separate. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NetworkSwitchSheet(
    currentNetwork: Network,
    onConfirm: (Network) -> Unit,
    onDismiss: () -> Unit,
) {
    var picked by remember(currentNetwork) {
        mutableStateOf(if (currentNetwork == Network.MAINNET) Network.DEVNET else Network.MAINNET)
    }
    val toMainnet = picked == Network.MAINNET

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = SurfaceCard,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 24.dp).padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.size(72.dp).background(WarnContainer, CircleShape), contentAlignment = Alignment.Center) {
                GeckoIcon(GeckoSymbol.PUBLIC, WarnAmber, size = 34.dp)
            }
            Spacer(Modifier.height(18.dp))
            Text(
                text = if (toMainnet) "Switch to Mainnet?" else "Switch to Devnet?",
                color = TextPrimary,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = "Mainnet uses real funds. Every payment still needs your approval in your wallet. Requests and history are kept separately per network.",
                color = TextSecondary,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(20.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                NetworkOptionCard(
                    title = "Mainnet",
                    subtitle = "real funds",
                    dotColor = GeckoGreen,
                    selected = picked == Network.MAINNET,
                    onClick = { picked = Network.MAINNET },
                    modifier = Modifier.weight(1f),
                )
                NetworkOptionCard(
                    title = "Devnet",
                    subtitle = "test only",
                    dotColor = WarnAmber,
                    selected = picked == Network.DEVNET,
                    onClick = { picked = Network.DEVNET },
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(22.dp))
            Button(
                onClick = { onConfirm(picked) },
                enabled = picked != currentNetwork,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = GeckoGreen,
                    contentColor = GeckoOnGreen,
                    disabledContainerColor = SurfaceElevated,
                    disabledContentColor = TextDisabled,
                ),
            ) {
                Text(
                    text = if (picked == currentNetwork) "Currently on ${if (picked == Network.MAINNET) "Mainnet" else "Devnet"}"
                    else if (toMainnet) "Switch to Mainnet" else "Switch to Devnet",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                Text("Cancel", color = TextSecondary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun NetworkOptionCard(
    title: String,
    subtitle: String,
    dotColor: androidx.compose.ui.graphics.Color,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.clip(RoundedCornerShape(16.dp)).clickable(role = Role.RadioButton, onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = if (selected) GeckoGreenTint else SurfaceElevated,
        border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) GeckoGreen else BorderSubtle),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).background(dotColor, CircleShape))
                if (selected) GeckoIcon(GeckoSymbol.CHECK_CIRCLE, GeckoGreen, size = 18.dp)
            }
            Text(title, color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(subtitle, color = TextSecondary, fontSize = 12.sp)
        }
    }
}

/** W54: Default request expiry picker modal sheet. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ExpiryPickerSheet(
    currentSeconds: Int,
    onSave: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var chosen by remember(currentSeconds) { mutableIntStateOf(currentSeconds) }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = SurfaceCard,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 24.dp).padding(bottom = 24.dp)) {
            Text("Default request expiry", color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(16.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingsModel.expiryOptions.forEach { opt ->
                    val selected = chosen == opt.seconds
                    Surface(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(role = Role.RadioButton) { chosen = opt.seconds },
                        shape = RoundedCornerShape(12.dp),
                        color = SurfaceElevated,
                        border = BorderStroke(1.dp, if (selected) GeckoGreen else BorderSubtle),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(opt.label, color = TextPrimary, style = TabularFigureStyle, fontSize = 15.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
                            GeckoIcon(
                                symbol = if (selected) GeckoSymbol.RADIO_BUTTON_CHECKED else GeckoSymbol.RADIO_BUTTON_UNCHECKED,
                                tint = if (selected) GeckoGreen else TextDisabled,
                                size = 22.dp,
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(
                "Applies to new requests only. Existing requests keep their expiry.",
                color = TextSecondary,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(20.dp))
            Button(
                onClick = { onSave(chosen) },
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
            ) { Text("Save", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                Text("Cancel", color = TextSecondary, fontSize = 14.sp)
            }
        }
    }
}

/** Feature 002: pick the currency the merchant types prices in. USDC = no conversion. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PricingCurrencySheet(
    current: FiatPricing.Currency,
    onSave: (FiatPricing.Currency) -> Unit,
    onDismiss: () -> Unit,
) {
    var chosen by remember(current) { mutableStateOf(current) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = SurfaceCard,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 24.dp).padding(bottom = 24.dp)) {
            Text("Local currency", color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            Text(
                "Used to price requests (switch on Receive) and to show the value of payments. GeckoTap converts with the CoinGecko USDC price. You always receive the USDC shown.",
                color = TextSecondary, fontSize = 13.sp, lineHeight = 18.sp,
            )
            Spacer(Modifier.height(14.dp))
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FiatPricing.Currency.FIATS.forEach { c ->
                    val selected = chosen == c
                    Surface(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(role = Role.RadioButton) { chosen = c },
                        shape = RoundedCornerShape(12.dp),
                        color = SurfaceElevated,
                        border = BorderStroke(1.dp, if (selected) GeckoGreen else BorderSubtle),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 11.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column {
                                Text(c.name, color = TextPrimary, fontSize = 15.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
                                Text(c.label, color = TextSecondary, fontSize = 12.sp)
                            }
                            GeckoIcon(
                                symbol = if (selected) GeckoSymbol.RADIO_BUTTON_CHECKED else GeckoSymbol.RADIO_BUTTON_UNCHECKED,
                                tint = if (selected) GeckoGreen else TextDisabled,
                                size = 22.dp,
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = { onSave(chosen) },
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
            ) { Text("Save", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
        }
    }
}
