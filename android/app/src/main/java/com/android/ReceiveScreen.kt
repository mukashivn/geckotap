package com.android

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.ui.GeckoIcon
import com.android.ui.GeckoSymbol
import com.android.ui.theme.BgPrimary
import com.android.ui.theme.BorderSubtle
import com.android.ui.theme.ErrorRed
import com.android.ui.theme.GeckoGreen
import com.android.ui.theme.GeckoOnGreen
import com.android.ui.theme.SurfaceCard
import com.android.ui.theme.SurfaceElevated
import com.android.ui.theme.TabularFigureStyle
import com.android.ui.theme.TextDisabled
import com.android.ui.theme.TextPrimary
import com.android.ui.theme.TextSecondary
import com.android.ui.theme.WarnAmber
import kotlinx.coroutines.delay

/**
 * W11–W17: Receive tab, focused on one job (amount -> QR): `<fiat> | USDC` switch, large amount, rate line, keypad, CTA.
 * The receive address lives in the header wallet chip ([ReceiveAddressSheet]); only exceptions show a one-line notice.
 */
@Composable
fun ReceiveScreen(
    connectedWallet: String?,
    network: Network,
    busy: Boolean,
    error: String?,
    usdcAccountFound: Boolean? = null,
    pricingCurrency: FiatPricing.Currency = FiatPricing.Currency.USD,
    fiatEntry: Boolean = false,
    onFiatEntryChange: (Boolean) -> Unit = {},
    quote: FiatPricing.Quote? = null,
    quoteLoading: Boolean = false,
    quoteError: String? = null,
    rateChanged: String? = null,
    onRefreshQuote: () -> Unit = {},
    onClearRateChanged: () -> Unit = {},
    onRecipientChanged: (String?) -> Unit = {},
    onCreate: (amount: String, recipient: String?, label: String?) -> Unit,
    onClearError: () -> Unit = {},
    /** Header wallet chip was tapped on this tab: show the receive-address sheet. */
    showAddressSheet: Boolean = false,
    onAddressSheetOpen: () -> Unit = {},
    onAddressSheetDismiss: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val fiatMode = fiatEntry && pricingCurrency.isFiat
    // Amount text belongs to one entry mode/currency: switching starts from empty.
    var amount by rememberSaveable(pricingCurrency, fiatMode) { mutableStateOf("") }
    var useOther by rememberSaveable { mutableStateOf(false) }
    var other by rememberSaveable { mutableStateOf("") }
    var confirmed by rememberSaveable { mutableStateOf(false) }
    var showConfirmAltSheet by remember { mutableStateOf(false) }

    val amountResult = ReceiveModel.parseAmountInput(amount)
    // Feature 002: refresh the CoinGecko rate on entry and every 60 s (the Worker caches 60 s). USDC mode uses it for the "≈" line.
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(pricingCurrency) {
        if (!pricingCurrency.isFiat) return@LaunchedEffect
        while (true) {
            onRefreshQuote()
            repeat(12) { delay(5_000); nowMs = System.currentTimeMillis() }
        }
    }
    val usableQuote = quote?.takeIf { fiatMode && it.currency == pricingCurrency && it.usable(nowMs) }
    // USDC mode: live reference value of the typed amount (FR-017); hidden without a fresh rate.
    val refQuote = quote?.takeIf { !fiatMode && it.currency == pricingCurrency && it.usable(nowMs) }
    val refText = refQuote?.let { q ->
        (amountResult as? ReceiveModel.Amount.Valid)?.atomic?.let { FiatPricing.referenceOf(it, q, JournalFiat.REFERENCE) }
    }?.let { FiatPricing.priceText(it) }
    val fiatResult = usableQuote?.let { ReceiveModel.fiatAmount(amount, it, network) }
    val fiatError = if (!fiatMode || amount.isEmpty() || usableQuote == null) null else when ((fiatResult as? ReceiveModel.FiatAmount.Invalid)?.reason) {
        null, ReceiveModel.Amount.Reason.EMPTY -> null
        ReceiveModel.Amount.Reason.TOO_LOW -> "Minimum is ${ReceiveModel.fiatLimit(ReceiveModel.MIN_ATOMIC, usableQuote, roundUp = true)} (0.01 USDC)."
        ReceiveModel.Amount.Reason.TOO_HIGH -> "Amount is too large."
        else -> null
    }
    // Show one validation message at a time (W13); keep empty / bare trailing dot calm until invalid.
    val amountError = if (amount.isEmpty() || amount == "0.") null else when ((amountResult as? ReceiveModel.Amount.Invalid)?.reason) {
        null, ReceiveModel.Amount.Reason.EMPTY -> null
        ReceiveModel.Amount.Reason.TOO_LOW -> "Minimum is 0.01 USDC."
        ReceiveModel.Amount.Reason.TOO_HIGH -> "Amount is too large."
        ReceiveModel.Amount.Reason.TOO_MANY_DECIMALS -> "USDC has at most 6 decimals."
        ReceiveModel.Amount.Reason.MALFORMED -> "Use digits and one decimal point, e.g. 0.10."
    }

    val recipient = ReceiveModel.resolveRecipient(connectedWallet, if (useOther) other else null, confirmed)
    val effectiveRecipient = when (recipient) {
        is ReceiveModel.Recipient.Ok -> recipient.address
        is ReceiveModel.Recipient.NeedsConfirmation -> recipient.address
        else -> null
    }
    LaunchedEffect(effectiveRecipient, network) {
        onRecipientChanged(effectiveRecipient)
    }

    val recipientError = if (useOther && other.isNotBlank() && recipient == ReceiveModel.Recipient.Invalid) {
        "Not a valid Solana address."
    } else null

    val amountValid = if (fiatMode) fiatResult is ReceiveModel.FiatAmount.Valid else amountResult is ReceiveModel.Amount.Valid
    val needsConfirmAlt = connectedWallet != null && useOther && recipient is ReceiveModel.Recipient.NeedsConfirmation
    val canCreate = !busy && amountValid && (
        recipient is ReceiveModel.Recipient.Ok ||
            needsConfirmAlt ||
            ShellModel.createNeedsConnect(connectedWallet != null)
        )

    BoxWithConstraints(modifier.fillMaxSize()) {
    // Short screens (e.g. 1080x2400 at 480 dpi is only ~530 dp tall): shrink keys and amount so nothing is pushed off screen.
    val compact = maxHeight < 620.dp
    val tiny = maxHeight < 560.dp
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
            .padding(top = 4.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        // Receive address lives in the header chip (sheet). Only exceptions get a one-line notice here (W14 / W16).
        val notice: Pair<String, Boolean>? = when {
            useOther && effectiveRecipient != null -> "To ${ShellModel.shortAddress(effectiveRecipient)} (other address)" to false
            useOther -> "Other address not set. Tap the wallet chip above." to true
            connectedWallet != null && usdcAccountFound == false -> "First payment creates your USDC account (payer pays ~0.002 SOL)" to true
            else -> null
        }
        if (notice != null) ReceiveNotice(
            text = notice.first, warn = notice.second,
            onClick = onAddressSheetOpen,
            onClear = if (useOther) ({ useOther = false; other = ""; confirmed = false }) else null,
        )

        // Amount block, centred in the free space between the notice and the keypad; scrolls only if it cannot fit.
        Box(
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (pricingCurrency.isFiat) EntryModeSwitch(
                    fiat = pricingCurrency.name, fiatSelected = fiatMode,
                    onSelect = { f -> if (f != fiatMode) onFiatEntryChange(f) },
                    modifier = Modifier.padding(bottom = if (compact) 6.dp else 12.dp),
                )
                Row(
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (!fiatMode) Text(
                        text = "$",
                        color = TextSecondary,
                        fontSize = 26.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                    val shown = if (fiatMode) FiatPricing.displayInput(amount) else AmountKeypad.display(amount)
                    // Shrink long amounts (no upper limit any more) so they stay on one line.
                    val base = if (compact) 44 else 52
                    val size = when {
                        shown.length <= 8 -> base
                        shown.length <= 11 -> base * 3 / 4
                        else -> base * 3 / 5
                    }
                    Text(
                        text = shown,
                        color = if (amountError != null || fiatError != null) ErrorRed else TextPrimary,
                        style = TabularFigureStyle,
                        fontSize = size.sp,
                        lineHeight = (size + 4).sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                }
                Text(
                    text = if (fiatMode) pricingCurrency.name else "USDC",
                    color = if (connectedWallet == null) GeckoGreen else TextSecondary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 2.dp),
                )
                Spacer(Modifier.height(if (compact) 2.dp else 4.dp))
                val shownError = if (fiatMode) fiatError else amountError
                if (shownError != null) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        GeckoIcon(GeckoSymbol.ERROR_OUTLINE, ErrorRed, size = 16.dp)
                        Text(shownError, color = ErrorRed, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    }
                } else if (fiatMode) {
                    val atomic = (fiatResult as? ReceiveModel.FiatAmount.Valid)?.atomic
                    Text(
                        text = when {
                            usableQuote == null -> "USDC amount needs a fresh CoinGecko rate"
                            atomic == null -> "You receive the USDC amount shown here"
                            else -> "You receive ${ReceiveModel.display(atomic)} USDC"
                        },
                        color = if (atomic != null) GeckoGreen else TextSecondary,
                        style = TabularFigureStyle,
                        fontSize = 13.sp,
                        fontWeight = if (atomic != null) FontWeight.SemiBold else FontWeight.Normal,
                    )
                } else if (refText != null) {
                    Text(refText, color = GeckoGreen, style = TabularFigureStyle, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                } else {
                    Text("Minimum 0.01 USDC", color = TextSecondary, style = TabularFigureStyle, fontSize = 12.sp)
                }
                // Rate + CoinGecko attribution sit in the fixed area so they never scroll off short screens.
                if (pricingCurrency.isFiat) RateLine(
                    currency = pricingCurrency, quote = quote?.takeIf { it.currency == pricingCurrency }, nowMs = nowMs,
                    loading = quoteLoading, error = quoteError, rateChanged = rateChanged, strict = fiatMode,
                    onRefresh = { onClearRateChanged(); onRefreshQuote() },
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }

        // Custom 3x4 keypad + sticky primary CTA
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
            NumericKeypad(
                keyHeight = when { tiny -> 40.dp; compact -> 44.dp; else -> 52.dp },
                onKey = { key -> amount = if (fiatMode) FiatPricing.press(amount, key, pricingCurrency) else AmountKeypad.press(amount, key) },
                decimalKey = !fiatMode || pricingCurrency.decimals > 0,
            )
            Button(
                onClick = {
                    if (needsConfirmAlt) {
                        showConfirmAltSheet = true
                    } else {
                        onCreate(amount, (recipient as? ReceiveModel.Recipient.Ok)?.address, null)
                    }
                },
                enabled = canCreate,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = GeckoGreen,
                    contentColor = GeckoOnGreen,
                    disabledContainerColor = SurfaceElevated,
                    disabledContentColor = TextDisabled,
                ),
            ) {
                if (busy) {
                    CircularProgressIndicator(Modifier.size(20.dp), color = GeckoOnGreen, strokeWidth = 2.dp)
                } else {
                    Text(
                        text = if (connectedWallet == null) "Connect wallet & create QR" else "Create QR",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
    }

    if (showAddressSheet) {
        ReceiveAddressSheet(
            connectedWallet = connectedWallet,
            useOther = useOther,
            other = other,
            otherError = recipientError,
            usdcAccountFound = usdcAccountFound,
            onCopyConnected = { connectedWallet?.let { copyAddressToClipboard(context, it) } },
            onUseOther = { useOther = true },
            onOtherChanged = { other = it.trim(); confirmed = false },
            onPasteOther = {
                val clip = (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
                if (!clip.isNullOrEmpty()) {
                    other = clip
                    confirmed = false
                }
            },
            onUseConnected = { useOther = false; other = ""; confirmed = false },
            onDismiss = onAddressSheetDismiss,
        )
    }

    // W15 Confirm different address warning sheet
    if (showConfirmAltSheet && connectedWallet != null && recipient is ReceiveModel.Recipient.NeedsConfirmation) {
        ConfirmAlternateAddressSheet(
            alternateAddress = recipient.address,
            connectedAddress = connectedWallet,
            onConfirm = {
                confirmed = true
                showConfirmAltSheet = false
                onCreate(amount, recipient.address, null)
            },
            onDismiss = { showConfirmAltSheet = false },
        )
    }

    // W17 Create QR failed bottom sheet
    if (error != null) {
        CreateQrFailedSheet(
            message = error,
            onRetry = {
                onClearError()
                val rec = (recipient as? ReceiveModel.Recipient.Ok)?.address
                if (amountValid) onCreate(amount, rec, null)
            },
            onDismiss = onClearError,
        )
    }
}

/** One-line notice above the amount, only for exceptions (other address / missing USDC account). */
@Composable
private fun ReceiveNotice(text: String, warn: Boolean, onClick: () -> Unit, onClear: (() -> Unit)?) {
    val tint = if (warn) WarnAmber else GeckoGreen
    Surface(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        color = tint.copy(alpha = 0.10f),
        border = BorderStroke(1.dp, tint.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = if (onClear != null) 4.dp else 12.dp, top = 6.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GeckoIcon(if (warn) GeckoSymbol.INFO else GeckoSymbol.ACCOUNT_BALANCE_WALLET, tint, size = 16.dp)
            Text(text, color = tint, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 2, lineHeight = 16.sp, modifier = Modifier.weight(1f))
            if (onClear != null) IconButton(onClick = onClear, modifier = Modifier.size(32.dp)) {
                GeckoIcon(GeckoSymbol.CLOSE, tint, size = 16.dp, contentDescription = "Use my connected wallet")
            }
        }
    }
}

/** W11 / W14 / W16 as a sheet opened from the header wallet chip: copy, receive to another address, USDC account state. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReceiveAddressSheet(
    connectedWallet: String?,
    useOther: Boolean,
    other: String,
    otherError: String?,
    usdcAccountFound: Boolean?,
    onCopyConnected: () -> Unit,
    onUseOther: () -> Unit,
    onOtherChanged: (String) -> Unit,
    onPasteOther: () -> Unit,
    onUseConnected: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1_600); copied = false } }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = SurfaceCard,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(horizontal = 24.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Receive to", color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            if (connectedWallet == null) {
                Text("No wallet connected. You will connect when you create the QR; payments go to that wallet.", color = TextSecondary, fontSize = 14.sp, lineHeight = 20.sp)
            } else {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = BgPrimary,
                    border = BorderStroke(1.dp, if (!useOther) GeckoGreen else BorderSubtle),
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button) { onUseConnected() },
                ) {
                    Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        GeckoIcon(if (!useOther) GeckoSymbol.RADIO_BUTTON_CHECKED else GeckoSymbol.RADIO_BUTTON_UNCHECKED, if (!useOther) GeckoGreen else TextSecondary, size = 20.dp)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("Connected wallet", color = TextSecondary, fontSize = 12.sp)
                            Text(ShellModel.shortAddress(connectedWallet), color = TextPrimary, style = TabularFigureStyle, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            when (usdcAccountFound) {
                                true -> Text("USDC account found", color = GeckoGreen, fontSize = 12.sp)
                                false -> Text("No USDC account yet. The first payment creates it (payer pays ~0.002 SOL).", color = WarnAmber, fontSize = 12.sp, lineHeight = 16.sp)
                                null -> Unit
                            }
                        }
                        IconButton(onClick = { onCopyConnected(); copied = true }) {
                            GeckoIcon(if (copied) GeckoSymbol.CHECK else GeckoSymbol.CONTENT_COPY, if (copied) GeckoGreen else TextSecondary, size = 20.dp, contentDescription = "Copy address")
                        }
                    }
                }
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = BgPrimary,
                    border = BorderStroke(1.dp, if (useOther) GeckoGreen else BorderSubtle),
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button) { onUseOther() },
                ) {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            GeckoIcon(if (useOther) GeckoSymbol.RADIO_BUTTON_CHECKED else GeckoSymbol.RADIO_BUTTON_UNCHECKED, if (useOther) GeckoGreen else TextSecondary, size = 20.dp)
                            Text("A different address", color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        }
                        if (useOther) OutlinedTextField(
                            value = other,
                            onValueChange = onOtherChanged,
                            singleLine = true,
                            placeholder = { Text("Paste a Solana address", color = TextDisabled, fontSize = 13.sp) },
                            isError = otherError != null,
                            supportingText = otherError?.let { msg -> { Text(msg, color = ErrorRed, fontSize = 11.sp) } },
                            trailingIcon = {
                                IconButton(onClick = onPasteOther) {
                                    GeckoIcon(GeckoSymbol.CONTENT_PASTE, TextSecondary, size = 20.dp, contentDescription = "Paste address")
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = SurfaceCard,
                                unfocusedContainerColor = SurfaceCard,
                                focusedBorderColor = GeckoGreen,
                                unfocusedBorderColor = BorderSubtle,
                                focusedTextColor = TextPrimary,
                                unfocusedTextColor = TextPrimary,
                                cursorColor = GeckoGreen,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            Button(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
            ) {
                Text("Done", fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun NumericKeypad(keyHeight: Dp, onKey: (String) -> Unit, decimalKey: Boolean = true) {
    val rows = listOf(
        listOf("1", "2", "3"),
        listOf("4", "5", "6"),
        listOf("7", "8", "9"),
        listOf(if (decimalKey) "." else "000", "0", AmountKeypad.BACKSPACE),
    )
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        rows.forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { key ->
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .height(keyHeight)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onKey(key) },
                        shape = RoundedCornerShape(12.dp),
                        color = SurfaceCard,
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            if (key == AmountKeypad.BACKSPACE) {
                                GeckoIcon(GeckoSymbol.BACKSPACE, TextPrimary, size = 22.dp, contentDescription = "Backspace")
                            } else {
                                Text(
                                    text = key,
                                    color = TextPrimary,
                                    style = TabularFigureStyle,
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** W15: Modal bottom sheet confirming payment will go to a non-wallet address. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConfirmAlternateAddressSheet(
    alternateAddress: String,
    connectedAddress: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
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
            Box(Modifier.size(72.dp).background(WarnAmber.copy(alpha = 0.14f), CircleShape), contentAlignment = Alignment.Center) {
                GeckoIcon(GeckoSymbol.WARNING, WarnAmber, size = 34.dp)
            }
            Spacer(Modifier.height(18.dp))
            Text("Receive to another address?", color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(10.dp))
            Text(
                text = "Payments will go to ${ShellModel.shortAddress(alternateAddress)}, not your connected wallet ${ShellModel.shortAddress(connectedAddress)}. Check every character. Payments sent to a wrong address cannot be recovered.",
                color = TextSecondary,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(14.dp))
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = BgPrimary,
                border = BorderStroke(1.dp, BorderSubtle),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = alternateAddress,
                    color = TextPrimary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(12.dp),
                )
            }
            Spacer(Modifier.height(24.dp))
            Button(
                onClick = onConfirm,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
            ) {
                Text("Yes, use this address", fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                Text("Cancel", color = TextSecondary, fontSize = 15.sp)
            }
        }
    }
}

/** W17: Modal bottom sheet when creating an invoice on the Worker fails. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CreateQrFailedSheet(
    message: String,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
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
            Box(Modifier.size(72.dp).background(WarnAmber.copy(alpha = 0.14f), CircleShape), contentAlignment = Alignment.Center) {
                GeckoIcon(GeckoSymbol.CLOUD_OFF, WarnAmber, size = 34.dp)
            }
            Spacer(Modifier.height(18.dp))
            Text("Could not create the request", color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(10.dp))
            Text(message, color = TextSecondary, fontSize = 14.sp, lineHeight = 20.sp, textAlign = TextAlign.Center)
            Spacer(Modifier.height(24.dp))
            Button(
                onClick = onRetry,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
            ) {
                Text("Try again", fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                Text("Close", color = TextSecondary, fontSize = 15.sp)
            }
        }
    }
}

/**
 * Feature 002: compact CoinGecko rate line under the amount (FR-004, FR-006). Lives in the fixed (non-scrolling) area so
 * the rate, its age and the attribution stay visible on short screens. [strict] = fiat entry: the rate is required, so
 * missing/old rates and errors are shown; in USDC entry the line only appears with a usable rate (it backs the "≈" value).
 */
@Composable
private fun RateLine(
    currency: FiatPricing.Currency,
    quote: FiatPricing.Quote?,
    nowMs: Long,
    loading: Boolean,
    error: String?,
    rateChanged: String?,
    strict: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val usable = quote?.usable(nowMs) == true
    if (!strict && !usable) return
    val msg = if (!strict) null else rateChanged ?: error ?: if (quote != null && !usable) "Rate is older than 5 minutes. Refresh before creating the QR." else null
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(enabled = !loading, role = Role.Button, onClickLabel = "Refresh rate", onClick = onRefresh)
                .padding(horizontal = 6.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = when {
                    quote != null -> "1 USDC = ${FiatPricing.formatRate(quote.rate)} ${currency.name} · ${FiatPricing.ageText(quote.ageMs(nowMs))}${if (quote.stale) " (cached)" else ""}"
                    loading -> "Loading CoinGecko rate…"
                    else -> "No rate"
                },
                color = if (msg != null) WarnAmber else TextSecondary,
                style = TabularFigureStyle, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1,
            )
            if (loading) CircularProgressIndicator(Modifier.size(12.dp), color = GeckoGreen, strokeWidth = 1.5.dp)
            else GeckoIcon(GeckoSymbol.REFRESH, GeckoGreen, size = 14.dp)
        }
        Text("Price data by CoinGecko", color = TextDisabled, fontSize = 10.sp, lineHeight = 12.sp)
        if (msg != null) Text(msg, color = WarnAmber, fontSize = 11.sp, lineHeight = 14.sp, textAlign = TextAlign.Center, maxLines = 2)
    }
}

/** Feature 002 (FR-003): `<fiat> | USDC` entry switch. Fiat = type the shop's price; USDC = shop already prices in USDC. */
@Composable
private fun EntryModeSwitch(fiat: String, fiatSelected: Boolean, onSelect: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .background(SurfaceCard)
            .border(1.dp, BorderSubtle, RoundedCornerShape(20.dp))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        listOf(true to fiat, false to "USDC").forEach { (isFiat, text) ->
            val selected = isFiat == fiatSelected
            Text(
                text = text,
                color = if (selected) com.android.ui.theme.GeckoOnGreen else TextSecondary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(17.dp))
                    .background(if (selected) GeckoGreen else androidx.compose.ui.graphics.Color.Transparent)
                    .clickable { onSelect(isFiat) }
                    .padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }
    }
}
