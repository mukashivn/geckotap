package com.android

import android.content.Context
import android.content.Intent
import android.net.Uri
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.platform.LocalContext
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
import kotlinx.coroutines.delay

/** W38–W3D: Review payment (direct / fee-changed / swap), Waiting for wallet, Confirming, Success. */
@Composable
fun ReviewScreen(
    stage: PayStage,
    network: Network,
    onApprove: () -> Unit,
    onCancel: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
    onQuoteExpired: (Long) -> Unit = {},
    /** Shown while GeckoTap waits for the wallet (before anything is sent): stops waiting and returns to the request. */
    onStopWaiting: () -> Unit = {},
) {
    val context = LocalContext.current
    val title = if (stage is PayStage.Review) "Review payment" else "Payment"
    val swapReview = (stage as? PayStage.Review)?.data?.takeIf { it.terms.maxInAtomic != null }
    LaunchedEffect(swapReview?.quoteValidUntilMs) {
        if (swapReview != null && swapReview.quoteValidUntilMs < swapReview.expiresAtMs) {
            delay((swapReview.quoteValidUntilMs - System.currentTimeMillis()).coerceAtLeast(0))
            onQuoteExpired(swapReview.quoteValidUntilMs)
        }
    }
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(BgPrimary)
            .navigationBarsPadding(),
    ) {
        TopFlowBar(
            title = title,
            network = network,
            useCloseIcon = false,
            onBack = if (stage is PayStage.Review) onCancel else onDone,
        )
        when (stage) {
            is PayStage.Review -> ReviewDetailsContent(stage, onApprove = onApprove, onCancel = onCancel, modifier = Modifier.weight(1f))
            is PayStage.Working -> WorkingContent(stage.message, stage.chainPhase, onStopWaiting = onStopWaiting, modifier = Modifier.weight(1f))
            is PayStage.Done -> SuccessContent(stage, context = context, onDone = onDone, modifier = Modifier.weight(1f))
            else -> Unit
        }
    }
}

/** W38 / W39 / W3A: Review payment summary with zero-ambiguity maximum debit & fee notice. */
@Composable
private fun ReviewDetailsContent(
    stage: PayStage.Review,
    onApprove: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val d = stage.data
    val context = LocalContext.current
    val isSwap = d.terms.maxInAtomic != null
    val left = countdown(d.quoteValidUntilMs)
    val maxInput = ReviewModel.display(d.terms.maxInAtomic ?: d.terms.amountAtomic, d.inputDecimals)
    val estimatedInput = ReviewModel.display(d.estimatedInputAtomic, d.inputDecimals)
    val amountDisplay = ReviewModel.display(d.terms.amountAtomic)

    Column(modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // W3A Amber warning if wallet changed fee or details moved
            stage.notice?.let { notice ->
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = WarnContainer,
                    border = BorderStroke(1.dp, WarnAmber.copy(alpha = 0.65f)),
                ) {
                    Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        GeckoIcon(GeckoSymbol.WARNING, WarnAmber, size = 20.dp)
                        Text(notice, color = TextPrimary, fontSize = 13.sp, lineHeight = 19.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }

            // Route card (W39 direct)
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = SurfaceCard,
                border = BorderStroke(1.dp, BorderSubtle),
            ) {
                Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RouteChip(GeckoSymbol.ATTACH_MONEY, d.inputSymbol)
                        GeckoIcon(GeckoSymbol.ARROW_FORWARD, TextSecondary, size = 20.dp)
                        RouteChip(GeckoSymbol.STOREFRONT, "Merchant", tint = GeckoGreen)
                    }
                    Text(
                        if (isSwap) "Quoted route: ${d.route.joinToString(" → ")} · USDC exact output" else "Direct transfer · no swap",
                        color = TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                    )
                }
            }

            // Merchant recipient card
            if (d.external) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = WarnContainer,
                    border = BorderStroke(1.dp, WarnAmber.copy(alpha = 0.6f)),
                ) {
                    Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        GeckoIcon(GeckoSymbol.INFO, WarnAmber, size = 18.dp)
                        Column(Modifier.weight(1f)) {
                            Text(
                                "External request to ${shortAddress(d.request.recipient)}. The merchant is not verified.",
                                color = TextPrimary,
                                fontSize = 12.sp,
                            )
                            TextButton(onClick = { copyAddressToClipboard(context, d.request.recipient) }) {
                                Text("Copy recipient address")
                            }
                        }
                    }
                }
            }

            // Financial summary card
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = SurfaceCard,
                border = BorderStroke(1.dp, BorderSubtle),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Merchant receives", color = TextSecondary, fontSize = 14.sp)
                        Text("$amountDisplay USDC (exact)", color = GeckoGreen, style = TabularFigureStyle, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                    HorizontalDivider(color = BorderSubtle)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                        Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("Most you can pay", color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                            Text("You cannot be charged more", color = TextSecondary, fontSize = 11.sp)
                        }
                        Text("$maxInput ${d.inputSymbol}", color = TextPrimary, style = TabularFigureStyle, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    }
                    HorizontalDivider(color = BorderSubtle)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Network fee", color = TextSecondary, fontSize = 14.sp)
                        Text(
                            text = "~${ReviewModel.lamportsToSol(d.terms.feeLamports)} SOL",
                            color = if (d.walletFeeNotice) WarnAmber else TextPrimary,
                            style = TabularFigureStyle,
                            fontSize = 14.sp,
                            fontWeight = if (d.walletFeeNotice) FontWeight.Bold else FontWeight.Medium,
                        )
                    }
                    if (isSwap) {
                        Text("Estimated to pay: $estimatedInput ${d.inputSymbol}", color = TextSecondary, fontSize = 14.sp)
                        Text("Left over after paying: ${d.leftoverAtomic?.let { "${ReviewModel.displayOrZero(it, d.inputDecimals)} ${d.inputSymbol}" } ?: "Unavailable"}", color = TextSecondary, fontSize = 14.sp)
                        if (d.terms.inputMint == SwapVerifier.NATIVE_MINT) {
                            val maxDebit = Math.addExact(checkNotNull(d.terms.maxInAtomic), ReviewModel.totalSolLamports(d.terms))
                            Text("Most you can pay in total: ${ReviewModel.lamportsToSol(maxDebit)} SOL", color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        }
                        if (d.temporaryRentLamports > 0) {
                            Text("Held temporarily: ${ReviewModel.lamportsToSol(d.temporaryRentLamports)} SOL", color = TextSecondary, fontSize = 14.sp)
                        }
                    }
                    if (d.terms.rentLamports > 0) {
                        HorizontalDivider(color = BorderSubtle)
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("One-time account cost (if needed)", color = TextSecondary, fontSize = 14.sp)
                                Text(
                                    "${ReviewModel.lamportsToSol(d.terms.rentLamports)} SOL · one-time",
                                    color = WarnAmber,
                                    style = TabularFigureStyle,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                            Text(
                                if (isSwap) "One-time rent for required token accounts." else "The merchant has no USDC account yet. Your payment creates it and covers this one-time cost.",
                                color = WarnAmber,
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                            )
                        }
                    }
                }
            }

            // Expiry + Shield reminder
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GeckoIcon(GeckoSymbol.SCHEDULE, if (left > 0) TextSecondary else WarnAmber, size = 16.dp)
                Spacer(Modifier.size(6.dp))
                Text(
                    text = if (left > 0) (if (isSwap) "Quote valid %02d:%02d" else "Review valid %02d:%02d").format(left / 60, left % 60) else if (isSwap) "Quote expired. Refreshing…" else "This request has expired.",
                    color = if (left > 0) TextSecondary else WarnAmber,
                    style = TabularFigureStyle,
                    fontSize = 12.sp,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top,
            ) {
                GeckoIcon(GeckoSymbol.SHIELD, TextSecondary, size = 18.dp, modifier = Modifier.padding(top = 1.dp))
                Text(
                    "Your wallet will show the exact transaction. Approve only if amounts match.",
                    color = TextSecondary,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
            }
        }

        Column(
            modifier = Modifier.fillMaxWidth().background(BgPrimary).padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = onApprove,
                enabled = left > 0,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = GeckoGreen,
                    contentColor = GeckoOnGreen,
                    disabledContainerColor = SurfaceElevated,
                    disabledContentColor = TextDisabled,
                ),
            ) { Text("Approve in wallet", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
            TextButton(onClick = onCancel, modifier = Modifier.fillMaxWidth().height(46.dp)) {
                Text("Back", color = TextSecondary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun RouteChip(symbol: GeckoSymbol, label: String, tint: androidx.compose.ui.graphics.Color = TextPrimary) {
    Surface(shape = CircleShape, color = SurfaceElevated, border = BorderStroke(1.dp, BorderSubtle)) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GeckoIcon(symbol, tint, size = 18.dp)
            Text(label, color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

/** W3B Waiting for wallet / W3C Confirming on Solana. */
@Composable
private fun WorkingContent(message: String, chainPhase: ReviewModel.ChainPhase?, onStopWaiting: () -> Unit, modifier: Modifier = Modifier) {
    val onChain = chainPhase != null
    Column(
        modifier = modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(Modifier.size(96.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(96.dp), color = GeckoGreen, trackColor = SurfaceElevated, strokeWidth = 3.dp)
            Box(Modifier.size(80.dp).background(SurfaceElevated, CircleShape), contentAlignment = Alignment.Center) {
                GeckoIcon(if (onChain) GeckoSymbol.SCHEDULE else GeckoSymbol.ACCOUNT_BALANCE_WALLET, GeckoGreen, size = 36.dp)
            }
        }
        Spacer(Modifier.height(24.dp))
        Text(
            text = when {
                onChain -> "Confirming on Solana"
                message.startsWith("Checking") -> "Preparing payment"
                else -> "Waiting for wallet…"
            },
            color = TextPrimary,
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = message,
            color = TextSecondary,
            fontSize = 14.sp,
            lineHeight = 20.sp,
            textAlign = TextAlign.Center,
        )
        if (chainPhase != null) {
            Spacer(Modifier.height(24.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = SurfaceCard,
                border = BorderStroke(1.dp, BorderSubtle),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    ReviewModel.chainSteps(chainPhase).forEach { step ->
                        ChainStep(step.label, done = step.done, active = step.active)
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            Text("Do not close the app. Do not pay again.", color = TextSecondary, fontSize = 12.sp)
        }
        if (chainPhase == null) {
            Spacer(Modifier.height(24.dp))
            Text(
                "Nothing is sent until you approve in your wallet. If your wallet is stuck, stop waiting and try again.",
                color = TextSecondary,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(10.dp))
            TextButton(onClick = onStopWaiting, modifier = Modifier.fillMaxWidth().height(46.dp)) {
                Text("Stop waiting", color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun ChainStep(label: String, done: Boolean, active: Boolean) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
                when {
                    done -> GeckoIcon(GeckoSymbol.CHECK_CIRCLE, GeckoGreen, size = 22.dp)
                    active -> CircularProgressIndicator(Modifier.size(20.dp), color = GeckoGreen, strokeWidth = 2.dp)
                    else -> GeckoIcon(GeckoSymbol.RADIO_BUTTON_UNCHECKED, TextDisabled, size = 22.dp)
                }
            }
            Text(label, color = if (done || active) TextPrimary else TextDisabled, fontSize = 14.sp, fontWeight = FontWeight.Medium)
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
            fontSize = 12.sp,
        )
    }
}

/** W3D: Verified payment success summary + Solscan link + Share. */
@Composable
private fun SuccessContent(
    stage: PayStage.Done,
    context: Context,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val receipt = stage.receipt
    var copiedSig by remember { mutableStateOf(false) }
    LaunchedEffect(copiedSig) { if (copiedSig) { delay(1_600); copiedSig = false } }
    val amountDisplay = receipt?.let { ReviewModel.display(it.merchantCreditAtomic) }

    Column(modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.size(96.dp).background(GeckoGreenTint, CircleShape), contentAlignment = Alignment.Center) {
                GeckoIcon(GeckoSymbol.CHECK, GeckoGreen, size = 46.dp)
            }
            Spacer(Modifier.height(18.dp))
            Text(
                text = if (amountDisplay != null) "Paid $amountDisplay USDC" else "Payment sent",
                color = TextPrimary,
                style = TabularFigureStyle,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(6.dp))
            stage.fiat?.let { f ->
                Text(FiatPricing.priceText(f), color = GeckoGreen, style = TabularFigureStyle, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                Text(FiatPricing.rateText(f), color = TextSecondary, fontSize = 11.sp, textAlign = TextAlign.Center)
                Spacer(Modifier.height(6.dp))
            }
            Text(stage.message, color = TextSecondary, fontSize = 14.sp, textAlign = TextAlign.Center)
            receipt?.let { PaymentRecovery.flagNote(it) }?.let { note ->
                Spacer(Modifier.height(12.dp))
                Surface(shape = RoundedCornerShape(16.dp), color = WarnContainer, border = BorderStroke(1.dp, WarnAmber.copy(alpha = 0.6f))) {
                    Text(note, color = WarnAmber, fontSize = 12.sp, modifier = Modifier.padding(12.dp))
                }
            }
            Spacer(Modifier.height(22.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = SurfaceCard,
                border = BorderStroke(1.dp, BorderSubtle),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (receipt != null) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Status", color = TextSecondary, fontSize = 14.sp)
                            Text(if (receipt.commitment == Commitment.FINALIZED) "Paid" else "Confirmed", color = GeckoGreen, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        }
                        HorizontalDivider(color = BorderSubtle)
                        HistoryModel.paidWithText(receipt.debitAtomic, receipt.debitMint, stage.network)?.let { paidWith ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("Paid with", color = TextSecondary, fontSize = 14.sp)
                                Text(paidWith, color = TextPrimary, style = TabularFigureStyle, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            }
                            HorizontalDivider(color = BorderSubtle)
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { copyAddressToClipboard(context, stage.signature); copiedSig = true },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Tx signature", color = TextSecondary, fontSize = 14.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(if (copiedSig) "Copied" else shortAddress(stage.signature), color = if (copiedSig) GeckoGreen else TextPrimary, style = TabularFigureStyle, fontSize = 14.sp)
                            GeckoIcon(if (copiedSig) GeckoSymbol.CHECK else GeckoSymbol.CONTENT_COPY, if (copiedSig) GeckoGreen else TextSecondary, size = 16.dp)
                        }
                    }
                    HorizontalDivider(color = BorderSubtle)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(stage.explorerUrl))) }
                            },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("View on Solscan", color = GeckoGreen, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        GeckoIcon(GeckoSymbol.OPEN_IN_NEW, GeckoGreen, size = 18.dp)
                    }
                }
            }
        }
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Button(
                onClick = onDone,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
            ) { Text("Done", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
            OutlinedButton(
                onClick = {
                    val shareBody = buildString {
                        append("GeckoTap payment receipt\n")
                        if (amountDisplay != null) append("Amount: $amountDisplay USDC\n")
                        stage.fiat?.let { append("Value: ${FiatPricing.priceText(it)} (${FiatPricing.rateText(it)})\n") }
                        receipt?.let { HistoryModel.paidWithText(it.debitAtomic, it.debitMint, stage.network) }?.let { append("Paid with: $it\n") }
                        append("Signature: ${stage.signature}\n")
                        append(stage.explorerUrl)
                    }
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, shareBody)
                    context.startActivity(Intent.createChooser(send, "Share receipt"))
                },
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
