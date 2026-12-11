package com.android

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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

/** W11–W17: Receive tab with Receiving-to card, large tabular amount, note input, 3x4 keypad, and modal sheets. */
@Composable
fun ReceiveScreen(
    connectedWallet: String?,
    network: Network,
    busy: Boolean,
    error: String?,
    usdcAccountFound: Boolean? = null,
    onRecipientChanged: (String?) -> Unit = {},
    onCreate: (amount: String, recipient: String?, label: String?) -> Unit,
    onClearError: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var amount by rememberSaveable { mutableStateOf("") }
    var useOther by rememberSaveable { mutableStateOf(false) }
    var other by rememberSaveable { mutableStateOf("") }
    var confirmed by rememberSaveable { mutableStateOf(false) }
    var showConfirmAltSheet by remember { mutableStateOf(false) }
    var label by rememberSaveable { mutableStateOf("") }
    var showNoteSheet by rememberSaveable { mutableStateOf(false) }
    var cardCopied by remember { mutableStateOf(false) }
    LaunchedEffect(cardCopied) { if (cardCopied) { delay(1_600); cardCopied = false } }

    val amountResult = ReceiveModel.parseAmountInput(amount)
    // Show one validation message at a time (W13); keep empty / bare trailing dot calm until invalid.
    val amountError = if (amount.isEmpty() || amount == "0.") null else when ((amountResult as? ReceiveModel.Amount.Invalid)?.reason) {
        null, ReceiveModel.Amount.Reason.EMPTY -> null
        ReceiveModel.Amount.Reason.TOO_LOW -> "Minimum is 0.01 USDC."
        ReceiveModel.Amount.Reason.TOO_HIGH -> "Maximum is 20 USDC."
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

    val amountValid = amountResult is ReceiveModel.Amount.Valid
    val needsConfirmAlt = connectedWallet != null && useOther && recipient is ReceiveModel.Recipient.NeedsConfirmation
    val canCreate = !busy && amountValid && (
        recipient is ReceiveModel.Recipient.Ok ||
            needsConfirmAlt ||
            ShellModel.createNeedsConnect(connectedWallet != null)
        )

    BoxWithConstraints(modifier.fillMaxSize()) {
    // Short screens (e.g. 1080x2400 at 480 dpi is only ~530 dp tall): shrink keys and amount so nothing is pushed off screen.
    val compact = maxHeight < 620.dp
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
            .padding(top = 4.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Receiving to card (W11 / W12 / W14 / W16)
            ReceivingToCard(
                connectedWallet = connectedWallet,
                useOther = useOther,
                other = other,
                otherError = recipientError,
                usdcAccountFound = usdcAccountFound,
                copied = cardCopied,
                onCopyConnected = {
                    connectedWallet?.let {
                        copyAddressToClipboard(context, it)
                        cardCopied = true
                    }
                },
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
            )

            // W16 missing USDC ATA banner
            if (connectedWallet != null && !useOther && usdcAccountFound == false) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = WarnAmber.copy(alpha = 0.10f),
                    border = BorderStroke(1.dp, WarnAmber.copy(alpha = 0.65f)),
                ) {
                    Text(
                        text = "The first payment creates your USDC account. The payer covers a one-time cost of about 0.002 SOL.",
                        color = WarnAmber,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
            }

            // Optional note: compact row, edited in a bottom sheet so the keyboard never covers the amount (W11)
            AddNoteRow(note = label, onClick = { showNoteSheet = true })
        }

        // Custom 3x4 keypad + sticky primary CTA
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
            // Large tabular USDC amount (W11 / W13)
            Column(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "$",
                        color = TextSecondary,
                        fontSize = 26.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                    Text(
                        text = AmountKeypad.display(amount),
                        color = if (amountError != null) ErrorRed else TextPrimary,
                        style = TabularFigureStyle,
                        fontSize = if (compact) 44.sp else 52.sp,
                        lineHeight = if (compact) 48.sp else 56.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Text(
                    text = "USDC",
                    color = if (connectedWallet == null) GeckoGreen else TextSecondary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 2.dp),
                )
                Spacer(Modifier.height(if (compact) 0.dp else 4.dp))
                if (amountError != null) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        GeckoIcon(GeckoSymbol.ERROR_OUTLINE, ErrorRed, size = 16.dp)
                        Text(amountError, color = ErrorRed, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    }
                } else {
                    Text("0.01 – 20 USDC", color = TextSecondary, style = TabularFigureStyle, fontSize = 12.sp)
                }
            }
            NumericKeypad(
                keyHeight = if (compact) 40.dp else 44.dp,
                onKey = { key -> amount = AmountKeypad.press(amount, key) },
            )
            Button(
                onClick = {
                    val cleanNote = label.ifBlank { null }
                    if (needsConfirmAlt) {
                        showConfirmAltSheet = true
                    } else {
                        onCreate(amount, (recipient as? ReceiveModel.Recipient.Ok)?.address, cleanNote)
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

    if (showNoteSheet) {
        NoteSheet(
            initial = label,
            onDone = { label = it; showNoteSheet = false },
            onDismiss = { showNoteSheet = false },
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
                onCreate(amount, recipient.address, label.ifBlank { null })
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
                if (amountValid) onCreate(amount, rec, label.ifBlank { null })
            },
            onDismiss = onClearError,
        )
    }
}

@Composable
private fun ReceivingToCard(
    connectedWallet: String?,
    useOther: Boolean,
    other: String,
    otherError: String?,
    usdcAccountFound: Boolean?,
    copied: Boolean,
    onCopyConnected: () -> Unit,
    onUseOther: () -> Unit,
    onOtherChanged: (String) -> Unit,
    onPasteOther: () -> Unit,
    onUseConnected: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = SurfaceCard,
        border = BorderStroke(1.dp, BorderSubtle),
    ) {
        if (connectedWallet == null) {
            // W12 No wallet connected
            Row(
                modifier = Modifier.padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Box(Modifier.size(40.dp).background(SurfaceElevated, CircleShape), contentAlignment = Alignment.Center) {
                    GeckoIcon(GeckoSymbol.ACCOUNT_BALANCE_WALLET, TextSecondary, size = 20.dp)
                }
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text("Receiving to", color = TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    Text("No wallet connected", color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "You will connect when you create the QR. Payments go to that wallet.",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    )
                }
            }
        } else if (!useOther) {
            // W11 / W16 Connected wallet summary
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Receiving to", color = TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        Row(
                            modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClick = onCopyConnected).padding(vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = if (copied) "Address copied" else ShellModel.shortAddress(connectedWallet),
                                color = if (copied) GeckoGreen else TextPrimary,
                                style = TabularFigureStyle,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            GeckoIcon(
                                symbol = if (copied) GeckoSymbol.CHECK else GeckoSymbol.CONTENT_COPY,
                                tint = if (copied) GeckoGreen else TextSecondary,
                                size = 15.dp,
                            )
                        }
                        Text(
                            text = "Use a different address",
                            color = GeckoGreen,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onUseOther).padding(vertical = 2.dp),
                        )
                    }
                    Column(
                        horizontalAlignment = Alignment.End,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        when (usdcAccountFound) {
                            true -> Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                                GeckoIcon(GeckoSymbol.CHECK_CIRCLE, GeckoGreen, size = 15.dp)
                                Text("USDC account found", color = GeckoGreen, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                            }
                            false -> Surface(
                                shape = CircleShape,
                                color = WarnAmber.copy(alpha = 0.12f),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    GeckoIcon(GeckoSymbol.INFO, WarnAmber, size = 14.dp)
                                    Text("No USDC account yet", color = WarnAmber, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                                }
                            }
                            null -> Unit
                        }
                        Surface(
                            shape = CircleShape,
                            color = SurfaceElevated,
                            border = BorderStroke(1.dp, BorderSubtle),
                        ) {
                            Text(
                                "USDC",
                                color = TextPrimary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
            }
        } else {
            // W14 Expanded alternate address input
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Receive to a different address", color = TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                OutlinedTextField(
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
                        focusedContainerColor = BgPrimary,
                        unfocusedContainerColor = BgPrimary,
                        focusedBorderColor = GeckoGreen,
                        unfocusedBorderColor = BorderSubtle,
                        focusedTextColor = TextPrimary,
                        unfocusedTextColor = TextPrimary,
                        cursorColor = GeckoGreen,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "Use my connected wallet",
                    color = GeckoGreen,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onUseConnected).padding(vertical = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun NumericKeypad(keyHeight: Dp, onKey: (String) -> Unit) {
    val rows = listOf(
        listOf("1", "2", "3"),
        listOf("4", "5", "6"),
        listOf("7", "8", "9"),
        listOf(".", "0", AmountKeypad.BACKSPACE),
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

/** Max note length sent as the request label. */
private const val NOTE_MAX_CHARS = 64

/** Compact row that shows "Add note" or the saved note; tapping opens [NoteSheet]. */
@Composable
private fun AddNoteRow(note: String, onClick: () -> Unit) {
    val hasNote = note.isNotBlank()
    Surface(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        color = SurfaceCard,
        border = BorderStroke(1.dp, BorderSubtle),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GeckoIcon(GeckoSymbol.EDIT_NOTE, if (hasNote) GeckoGreen else TextSecondary, size = 18.dp)
            Text(
                text = if (hasNote) note else "Add note",
                color = if (hasNote) TextPrimary else TextSecondary,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (hasNote) Text("Edit", color = GeckoGreen, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        }
    }
}

/** Bottom sheet to type the optional note. Content sits above the keyboard (imePadding). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NoteSheet(initial: String, onDone: (String) -> Unit, onDismiss: () -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var text by rememberSaveable { mutableStateOf(initial) }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = SurfaceCard,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(horizontal = 24.dp).padding(bottom = 24.dp),
        ) {
            Text("Note for the payer", color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            Text("The payer will see this note.", color = TextSecondary, fontSize = 14.sp)
            Spacer(Modifier.height(16.dp))
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.take(NOTE_MAX_CHARS) },
                singleLine = true,
                placeholder = { Text("e.g. Coffee", color = TextDisabled, fontSize = 14.sp) },
                supportingText = { Text("${text.length}/$NOTE_MAX_CHARS", color = TextSecondary, fontSize = 11.sp) },
                trailingIcon = if (text.isNotEmpty()) {
                    {
                        IconButton(onClick = { text = "" }) {
                            GeckoIcon(GeckoSymbol.CLOSE, TextSecondary, size = 18.dp, contentDescription = "Clear note")
                        }
                    }
                } else null,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onDone(text.trim()) }),
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = BgPrimary,
                    unfocusedContainerColor = BgPrimary,
                    focusedBorderColor = GeckoGreen,
                    unfocusedBorderColor = BorderSubtle,
                    focusedTextColor = TextPrimary,
                    unfocusedTextColor = TextPrimary,
                    cursorColor = GeckoGreen,
                ),
                modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
            )
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = { onDone(text.trim()) },
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
            ) {
                Text("Done", fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}
