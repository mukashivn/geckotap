package com.android

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import com.android.ui.theme.InfoBlue
import com.android.ui.theme.InfoContainer
import com.android.ui.theme.SurfaceCard
import com.android.ui.theme.SurfaceElevated
import com.android.ui.theme.TabularFigureStyle
import com.android.ui.theme.TextDisabled
import com.android.ui.theme.TextPrimary
import com.android.ui.theme.TextSecondary
import com.android.ui.theme.WarnAmber
import com.android.ui.theme.WarnContainer
import kotlinx.coroutines.delay

internal fun shortAddress(a: String) = ShellModel.shortAddress(a)

@Composable
internal fun TopFlowBar(
    title: String,
    network: Network,
    useCloseIcon: Boolean = false,
    onBack: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .height(56.dp)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                GeckoIcon(
                    symbol = if (useCloseIcon) GeckoSymbol.CLOSE else GeckoSymbol.ARROW_BACK,
                    tint = TextPrimary,
                    size = 24.dp,
                    contentDescription = if (useCloseIcon) "Close" else "Back",
                )
            }
            Text(title, color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        }
        Box(Modifier.padding(end = 8.dp)) { NetworkBadgePill(network) }
    }
}

@Composable
internal fun countdown(expiresAtMs: Long): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(expiresAtMs) { while (true) { now = System.currentTimeMillis(); delay(1_000) } }
    return ((expiresAtMs - now) / 1000).coerceAtLeast(0)
}

/** W24 + W31–W37: Pay flow (Resolving skeleton, Request + ranked options, Preparing verification). */
@Composable
fun PayScreen(
    stage: PayStage,
    error: String?,
    network: Network,
    payer: String?,
    onSubmit: (String) -> Unit,
    onConnect: () -> Unit,
    onReview: (String) -> Unit,
    onScanAgain: () -> Unit = {},
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(BgPrimary)
            .navigationBarsPadding(),
    ) {
        TopFlowBar(title = "Pay", network = network, useCloseIcon = true, onBack = onBack)
        when (stage) {
            is PayStage.Input -> {
                // Transient fallback before MainActivity pops back to Scan sheet.
                Box(Modifier.weight(1f).fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    Text(error ?: "Returning to Scan…", color = TextSecondary, textAlign = TextAlign.Center)
                }
            }
            is PayStage.Resolving -> PayResolvingSkeleton(Modifier.weight(1f))
            is PayStage.Request -> PayRequestContent(
                stage = stage,
                network = network,
                payer = payer,
                error = error,
                onCopyAddress = { copyAddressToClipboard(context, stage.request.recipient) },
                onConnect = onConnect,
                onReview = onReview,
                onScanAgain = onScanAgain,
                onBack = onBack,
                modifier = Modifier.weight(1f),
            )
            is PayStage.Building -> PayPreparingContent(onCancel = onBack, modifier = Modifier.weight(1f))
            else -> Unit
        }
    }
}

/** W24: Opening payment link skeleton while POST /v1/invoices/resolve runs. */
@Composable
private fun PayResolvingSkeleton(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(Modifier.size(18.dp), color = GeckoGreen, strokeWidth = 2.dp)
            Spacer(Modifier.size(10.dp))
            Text("Checking this payment request…", color = TextSecondary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = SurfaceCard,
            border = BorderStroke(1.dp, BorderSubtle),
        ) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Box(Modifier.size(width = 160.dp, height = 16.dp).background(SurfaceElevated, CircleShape))
                HorizontalDivider(color = BorderSubtle)
                Box(Modifier.size(width = 180.dp, height = 36.dp).background(SurfaceElevated, RoundedCornerShape(10.dp)))
            }
        }
        Box(Modifier.size(width = 140.dp, height = 14.dp).background(SurfaceElevated, CircleShape))
        repeat(3) {
            Surface(
                modifier = Modifier.fillMaxWidth().height(72.dp),
                shape = RoundedCornerShape(16.dp),
                color = SurfaceCard,
                border = BorderStroke(1.dp, BorderSubtle),
            ) {}
        }
    }
}

/** W31–W36: Request summary, status/warning banners, token choice rows, and sticky Pay/Connect CTA. */
@Composable
private fun PayRequestContent(
    stage: PayStage.Request,
    network: Network,
    payer: String?,
    error: String?,
    onCopyAddress: () -> Unit,
    onConnect: () -> Unit,
    onReview: (String) -> Unit,
    onScanAgain: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val left = countdown(stage.expiresAtMs)
    val expired = left == 0L
    val amountDisplay = ReviewModel.display(stage.request.amountAtomic)
    var selectedMint by remember(stage.request.reference) { mutableStateOf(stage.request.mint) }
    val swapsEnabled = SwapReviewPolicy.LIVE_SWAP_ENABLED && stage.request.memo == null
    val selectedOption = SwapReviewPolicy.select(network, stage.request.mint, selectedMint, stage.options,
        swapsEnabled, System.currentTimeMillis(), stage.expiresAtMs)

    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1_600); copied = false } }

    Column(modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Merchant summary card (W31 / W32 / W35 / W36)
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = SurfaceCard,
                border = BorderStroke(1.dp, BorderSubtle),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Pay to", color = TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { onCopyAddress(); copied = true }
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = if (copied) "Copied" else shortAddress(stage.request.recipient),
                                    color = if (copied) GeckoGreen else TextPrimary,
                                    style = TabularFigureStyle,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                GeckoIcon(
                                    symbol = if (copied) GeckoSymbol.CHECK else GeckoSymbol.CONTENT_COPY,
                                    tint = if (copied) GeckoGreen else TextSecondary,
                                    size = 14.dp,
                                )
                            }
                        }
                        if (stage.external) {
                            Surface(
                                shape = CircleShape,
                                color = WarnContainer,
                                border = BorderStroke(1.dp, WarnAmber),
                            ) {
                                Text(
                                    "External request",
                                    color = WarnAmber,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                            }
                        } else {
                            Surface(shape = RoundedCornerShape(8.dp), color = SurfaceElevated) {
                                Text(
                                    "#${stage.request.reference.take(4).uppercase()}",
                                    color = TextSecondary,
                                    style = TabularFigureStyle,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }

                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "$amountDisplay USDC",
                            color = TextPrimary,
                            style = TabularFigureStyle,
                            fontSize = 38.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        stage.fiat?.let { f ->
                            Text(
                                if (f.isPrice) "Merchant price ${FiatPricing.priceText(f)}" else "Value ${FiatPricing.priceText(f)}",
                                color = GeckoGreen, style = TabularFigureStyle, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                            )
                            Text(FiatPricing.rateText(f), color = TextSecondary, fontSize = 11.sp)
                        }
                        stage.request.label?.let {
                            Spacer(Modifier.height(4.dp))
                            Text(it, color = TextSecondary, fontSize = 13.sp)
                        }
                    }

                    HorizontalDivider(color = BorderSubtle)

                    Column(verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                        if (!stage.external) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                GeckoIcon(GeckoSymbol.VERIFIED_USER, GeckoGreen, size = 16.dp)
                                Text("Request checked", color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                            }
                        }
                        if (expired) {
                            Surface(shape = CircleShape, color = WarnContainer) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    GeckoIcon(GeckoSymbol.SCHEDULE, WarnAmber, size = 14.dp)
                                    Text("Expired", color = WarnAmber, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        } else {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                GeckoIcon(GeckoSymbol.SCHEDULE, TextSecondary, size = 15.dp)
                                Text(
                                    text = "Expires in %02d:%02d".format(left / 60, left % 60),
                                    color = TextSecondary,
                                    style = TabularFigureStyle,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                }
            }

            // W35 Expired banner
            if (expired) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = ErrorContainer,
                    border = BorderStroke(1.dp, ErrorRed.copy(alpha = 0.6f)),
                ) {
                    Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        GeckoIcon(GeckoSymbol.ERROR_OUTLINE, ErrorRed, size = 20.dp)
                        Text(
                            "This request has expired. Nothing was sent. Ask the merchant for a new request.",
                            color = TextPrimary,
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                        )
                    }
                }
            }

            // W36 External unverified merchant warning banner
            if (stage.external) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = WarnContainer,
                    border = BorderStroke(1.dp, WarnAmber.copy(alpha = 0.7f)),
                ) {
                    Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        GeckoIcon(GeckoSymbol.INFO, WarnAmber, size = 20.dp)
                        Text(
                            "This request did not come from GeckoTap. The merchant is not verified. Check the address with the merchant before paying.",
                            color = TextPrimary,
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                        )
                    }
                }
            }

            // W32 Not connected banner
            if (payer == null && !expired) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = InfoContainer,
                    border = BorderStroke(1.dp, InfoBlue.copy(alpha = 0.45f)),
                ) {
                    Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        GeckoIcon(GeckoSymbol.INFO, InfoBlue, size = 20.dp)
                        Text(
                            "Connect your wallet to see which tokens you can pay with and your balances.",
                            color = TextPrimary,
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                        )
                    }
                }
            }

            // W34 Market estimates unavailable banner
            stage.optionsNote?.let { note ->
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = WarnContainer,
                    border = BorderStroke(1.dp, WarnAmber.copy(alpha = 0.55f)),
                ) {
                    Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        GeckoIcon(GeckoSymbol.WARNING, WarnAmber, size = 20.dp)
                        Text(note, color = TextPrimary, fontSize = 13.sp, lineHeight = 19.sp)
                    }
                }
            }

            // Token options (W31 / W33 / W34)
            OptionsSection(
                stage = stage,
                amountDisplay = amountDisplay,
                network = network,
                connected = payer != null,
                expired = expired,
                selectedMint = selectedMint,
                swapsEnabled = swapsEnabled,
                onSelect = { selectedMint = it },
            )

            stage.attribution?.let { attr ->
                val ageLabel = stage.marketAgeSec?.let { sec ->
                    val ago = if (sec < 60) "${sec}s ago" else "${sec / 60}m ago"
                    val staleTag = if (stage.marketStale) " · stale" else ""
                    " · Updated $ago$staleTag"
                }.orEmpty()
                Text(
                    text = "$attr$ageLabel",
                    color = TextSecondary,
                    fontSize = 11.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                )
            }
            error?.let {
                Text(it, color = ErrorRed, fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            }
        }

        // Sticky CTA bar
        Column(
            modifier = Modifier.fillMaxWidth().background(BgPrimary).padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (expired) {
                Button(
                    onClick = onScanAgain,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = RoundedCornerShape(28.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
                ) { Text("Scan a new QR", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth().height(44.dp)) {
                    Text("Close", color = TextSecondary, fontSize = 14.sp)
                }
            } else if (payer == null) {
                Button(
                    onClick = onConnect,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = RoundedCornerShape(28.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        GeckoIcon(GeckoSymbol.ACCOUNT_BALANCE_WALLET, GeckoOnGreen, size = 20.dp)
                        Text("Connect wallet to pay", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                }
            } else {
                Button(
                    onClick = { selectedOption?.let { onReview(it.mint) } },
                    enabled = selectedOption != null,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = RoundedCornerShape(28.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = GeckoGreen,
                        contentColor = GeckoOnGreen,
                        disabledContainerColor = SurfaceElevated,
                        disabledContentColor = TextDisabled,
                    ),
                ) { Text(if (selectedMint == stage.request.mint) "Pay $amountDisplay USDC" else "Review ${HistoryModel.tokenSymbolForMint(selectedMint, network)} swap", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OptionsSection(
    stage: PayStage.Request,
    amountDisplay: String,
    network: Network,
    connected: Boolean,
    expired: Boolean,
    selectedMint: String,
    swapsEnabled: Boolean,
    onSelect: (String) -> Unit,
) {
    val options = stage.options ?: return
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Choose how to pay", color = TextSecondary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(
                text = if (network == Network.DEVNET) "Devnet · direct only" else if (swapsEnabled) "Exact-output options" else "Swaps unavailable",
                color = TextSecondary,
                fontSize = 12.sp,
            )
        }
        options.forEach { o ->
            val mint = if (o.direct) stage.request.mint else o.mint
            val available = !expired && connected && SwapReviewPolicy.select(network, stage.request.mint,
                mint, options, swapsEnabled, System.currentTimeMillis(), stage.expiresAtMs) != null
            val selected = mint == selectedMint && available
            val dimmed = !o.eligible || expired || (!o.direct && (network != Network.MAINNET || !swapsEnabled))
            Surface(
                modifier = Modifier.fillMaxWidth().clickable(enabled = available) { onSelect(mint) },
                shape = RoundedCornerShape(16.dp),
                color = SurfaceCard,
                border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) GeckoGreen else BorderSubtle),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = o.symbol,
                                color = if (dimmed) TextSecondary else TextPrimary,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false,
                            )
                            if (o.direct) {
                                Surface(shape = CircleShape, color = if (o.eligible) GeckoGreen.copy(alpha = 0.14f) else SurfaceElevated) {
                                    Text(
                                        text = if (o.eligible) "Direct · no swap" else "Direct",
                                        color = if (o.eligible) GeckoGreen else TextSecondary,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                    )
                                }
                            }
                            // Never label missing-cost or ineligible rows as cheapest.
                            if (o.cheapest && !dimmed && o.effectiveCostUsd != null) {
                                Surface(shape = CircleShape, color = GeckoGreen.copy(alpha = 0.18f)) {
                                    Text(
                                        text = "Cheapest",
                                        color = GeckoGreen,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                        val reasons = o.reasons.map(::reasonText).ifEmpty {
                            when {
                                o.direct || available -> emptyList()
                                network == Network.DEVNET -> listOf("Swaps available on Mainnet only")
                                stage.request.memo != null -> listOf("Swap unavailable for requests with a memo")
                                !swapsEnabled -> listOf("Swaps not enabled")
                                else -> emptyList()
                            }
                        }
                        if (reasons.isNotEmpty()) {
                            Text(
                                text = "Unavailable: ${reasons.joinToString(", ")}",
                                color = WarnAmber,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        if (o.flags.isNotEmpty()) {
                            Text(
                                text = o.flags.joinToString(" · ") { flagText(it) },
                                color = TextDisabled,
                                fontSize = 11.sp,
                            )
                        }
                        if (connected && o.balanceAtomic != null) {
                            Text(
                                text = "Balance ${ReviewModel.displayOrZero(o.balanceAtomic, o.decimals)} ${o.symbol}",
                                color = TextSecondary,
                                style = TabularFigureStyle,
                                fontSize = 12.sp,
                            )
                        }
                    }
                    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val payText = when {
                            o.direct -> "$amountDisplay USDC"
                            o.estimatedInput != null -> "≈ ${o.estimatedInput} ${o.symbol}"
                            else -> "Unavailable"
                        }
                        Text(
                            text = payText,
                            color = if (dimmed) TextSecondary else TextPrimary,
                            style = TabularFigureStyle,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        o.effectiveCostUsd?.let { cost ->
                            Text(
                                text = "~$$cost total",
                                color = TextSecondary,
                                style = TabularFigureStyle,
                                fontSize = 11.sp,
                            )
                        }
                        if (selected) {
                            GeckoIcon(GeckoSymbol.RADIO_BUTTON_CHECKED, GeckoGreen, size = 20.dp)
                        }
                    }
                }
            }
        }
    }
}

/** W37: Preparing & verifying transaction on phone RPC. */
@Composable
private fun PayPreparingContent(onCancel: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(Modifier.size(96.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(96.dp), color = GeckoGreen, trackColor = SurfaceElevated, strokeWidth = 3.dp)
                Box(Modifier.size(80.dp).background(SurfaceCard, CircleShape), contentAlignment = Alignment.Center) {
                    GeckoIcon(GeckoSymbol.SHIELD, GeckoGreen, size = 36.dp)
                }
            }
            Spacer(Modifier.height(24.dp))
            Text("Getting your payment ready", color = TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(24.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = SurfaceCard,
                border = BorderStroke(1.dp, BorderSubtle),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    PrepRow("Preparing your payment", done = true, active = false)
                    PrepRow("Checking with Solana", done = false, active = true)
                    PrepRow("Matching it to the request", done = false, active = false)
                }
            }
            Spacer(Modifier.height(16.dp))
            Text("Nothing is signed or sent yet.", color = TextSecondary, fontSize = 13.sp, textAlign = TextAlign.Center)
        }
        Box(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp)) {
            OutlinedButton(
                onClick = onCancel,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                border = BorderStroke(1.dp, BorderSubtle),
            ) { Text("Cancel", color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
        }
    }
}

@Composable
private fun PrepRow(label: String, done: Boolean, active: Boolean) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
            when {
                done -> GeckoIcon(GeckoSymbol.CHECK_CIRCLE, GeckoGreen, size = 22.dp)
                active -> CircularProgressIndicator(Modifier.size(20.dp), color = GeckoGreen, strokeWidth = 2.dp)
                else -> GeckoIcon(GeckoSymbol.RADIO_BUTTON_UNCHECKED, TextDisabled, size = 22.dp)
            }
        }
        Text(label, color = if (done || active) TextPrimary else TextDisabled, fontSize = 14.sp, fontWeight = if (active) FontWeight.Medium else FontWeight.Normal)
    }
}

private fun reasonText(code: String) = when (code) {
    "INSUFFICIENT_BALANCE_ESTIMATE" -> "Balance too low"
    "INSUFFICIENT_SOL_FOR_FEES" -> "Not enough SOL for fees or rent"
    "SWAP_MAINNET_ONLY" -> "Mainnet only"
    "SWAP_DISABLED" -> "Swap not enabled"
    "NO_PRICE" -> "Price data unavailable"
    else -> code.lowercase().replace('_', ' ')
}

private fun flagText(code: String) = when (code) {
    "STALE_LAST_TRADE" -> "Stale last trade"
    "LAST_TRADE_UNKNOWN" -> "Last trade unknown"
    "LOW_RESERVE" -> "Thin liquidity"
    "RESERVE_UNKNOWN" -> "Liquidity unknown"
    "VOLATILE_24H" -> "High 24h volatility"
    "STABLE_DEPEG" -> "Off $1.00 peg"
    "MARKET_STALE" -> "Stale market data"
    "MARKET_DATA_MAINNET_ONLY" -> "Mainnet price reference"
    "PRICE_UNKNOWN" -> "Price unknown"
    "FEE_ESTIMATE_UNAVAILABLE" -> "Fee cost unknown"
    else -> code.lowercase().replace('_', ' ')
}
