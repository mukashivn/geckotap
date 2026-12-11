package com.android

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.android.ui.GeckoIcon
import com.android.ui.GeckoSymbol
import com.android.ui.theme.BgPrimary
import com.android.ui.theme.BorderSubtle
import com.android.ui.theme.ErrorContainer
import com.android.ui.theme.ErrorRed
import com.android.ui.theme.GeckoGreen
import com.android.ui.theme.GeckoOnGreen
import com.android.ui.theme.SurfaceCard
import com.android.ui.theme.SurfaceElevated
import com.android.ui.theme.TextDisabled
import com.android.ui.theme.TextPrimary
import com.android.ui.theme.TextSecondary
import com.android.ui.theme.WarnAmber
import com.android.ui.theme.WarnContainer
import java.util.concurrent.Executors

private const val TAG = "ScanScreen"

/**
 * W21–W2A: Scan tab — live camera viewfinder with cutout & torch (W21), permission-denied state (W22),
 * paste payment link sheet (W23), and designed link error sheets (W25–W2A). Camera, paste, and external
 * intents all converge on [PayLink.fromInput].
 */
@Composable
fun ScanScreen(
    network: Network,
    linkError: PayLink.LinkError?,
    onValid: (String) -> Unit,
    onLinkError: (PayLink.LinkError?) -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    var asked by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        granted = ok
        asked = true
    }
    LaunchedEffect(Unit) { if (!granted) launcher.launch(Manifest.permission.CAMERA) }

    var showPasteSheet by remember { mutableStateOf(false) }
    var flashOn by remember { mutableStateOf(false) }
    val currentOnValid by rememberUpdatedState(onValid)
    val currentOnLinkError by rememberUpdatedState(onLinkError)
    val paused = linkError != null || showPasteSheet

    fun handle(source: PayLink.Source, raw: String?) {
        when (val r = PayLink.fromInput(source, raw, network)) {
            is PayLink.Result.Valid -> {
                currentOnLinkError(null)
                currentOnValid(raw.orEmpty().trim())
            }
            is PayLink.Result.Invalid -> {
                currentOnLinkError(PayLink.classifyError(r.code, r.message, raw?.trim()))
            }
        }
    }

    Box(modifier.fillMaxSize()) {
        if (granted) {
            // W21 Camera viewfinder
            Box(Modifier.fillMaxSize()) {
                CameraPreview(
                    flashOn = flashOn,
                    paused = paused,
                    onText = { handle(PayLink.Source.CAMERA, it) },
                    modifier = Modifier.fillMaxSize(),
                )
                ViewfinderOverlay(Modifier.fillMaxSize())
                // Bottom controls: centered hint pill above flashlight (left) and paste link pill
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp)
                        .padding(bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Surface(
                        shape = CircleShape,
                        color = SurfaceCard.copy(alpha = 0.88f),
                        border = BorderStroke(1.dp, BorderSubtle),
                    ) {
                        Text(
                            text = "Scan a Solana Pay USDC QR",
                            color = TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Start,
                    ) {
                        Surface(
                            modifier = Modifier.size(52.dp).clip(CircleShape).clickable { flashOn = !flashOn },
                            shape = CircleShape,
                            color = SurfaceCard.copy(alpha = 0.9f),
                            border = BorderStroke(1.dp, if (flashOn) GeckoGreen else BorderSubtle),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                GeckoIcon(
                                    symbol = if (flashOn) GeckoSymbol.FLASHLIGHT_ON else GeckoSymbol.FLASHLIGHT_OFF,
                                    tint = if (flashOn) GeckoGreen else TextPrimary,
                                    size = 24.dp,
                                    contentDescription = "Toggle flashlight",
                                )
                            }
                        }
                    }
                    OutlinedButton(
                        onClick = { showPasteSheet = true },
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                        shape = RoundedCornerShape(28.dp),
                        border = BorderStroke(1.dp, BorderSubtle),
                        colors = ButtonDefaults.outlinedButtonColors(containerColor = SurfaceCard.copy(alpha = 0.92f)),
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            GeckoIcon(GeckoSymbol.CONTENT_PASTE, TextSecondary, size = 20.dp)
                            Text("Paste payment link", color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }
        } else {
            // W22 Camera permission denied / off
            Column(
                modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(Modifier.weight(1f))
                Box(Modifier.size(96.dp).background(SurfaceCard, CircleShape), contentAlignment = Alignment.Center) {
                    GeckoIcon(GeckoSymbol.NO_PHOTOGRAPHY, TextSecondary, size = 40.dp)
                }
                Spacer(Modifier.height(22.dp))
                Text("Camera access is off", color = TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                Spacer(Modifier.height(10.dp))
                Text(
                    "Allow camera access to scan payment QRs, or paste a payment link instead.",
                    color = TextSecondary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.weight(1f))
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { launcher.launch(Manifest.permission.CAMERA) },
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                        shape = RoundedCornerShape(28.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
                    ) {
                        Text("Allow camera", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(
                        onClick = { showPasteSheet = true },
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                        shape = RoundedCornerShape(28.dp),
                        border = BorderStroke(1.dp, BorderSubtle),
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            GeckoIcon(GeckoSymbol.CONTENT_PASTE, TextPrimary, size = 20.dp)
                            Text("Paste payment link", color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                    if (asked) {
                        TextButton(
                            onClick = {
                                val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                                runCatching { context.startActivity(i) }
                            },
                            modifier = Modifier.fillMaxWidth().height(44.dp),
                        ) {
                            Text("Open app settings", color = GeckoGreen, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }
        }
    }

    // W23 Paste payment link sheet
    if (showPasteSheet) {
        PastePaymentLinkSheet(
            network = network,
            onContinue = { pasted ->
                showPasteSheet = false
                handle(PayLink.Source.PASTE, pasted)
            },
            onDismiss = { showPasteSheet = false },
        )
    }

    // W25–W2A Link error sheets
    if (linkError != null) {
        LinkErrorSheet(
            error = linkError,
            appNetwork = network,
            onScanAgain = { onLinkError(null) },
            onPasteInstead = {
                onLinkError(null)
                showPasteSheet = true
            },
            onRetryOffline = {
                val raw = linkError.rawInput
                onLinkError(null)
                if (!raw.isNullOrBlank()) handle(PayLink.Source.PASTE, raw)
            },
            onOpenSettings = {
                onLinkError(null)
                onOpenSettings()
            },
            onClose = { onLinkError(null) },
        )
    }
}

@Composable
private fun ViewfinderOverlay(modifier: Modifier = Modifier) {
    Canvas(modifier.graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)) {
        drawRect(Color.Black.copy(alpha = 0.56f))
        val box = minOf(size.width * 0.66f, 256.dp.toPx())
        val left = (size.width - box) / 2f
        val top = (size.height - box) / 2f - 28.dp.toPx()
        val r = 20.dp.toPx()
        drawRoundRect(
            color = Color.Transparent,
            topLeft = Offset(left, top),
            size = Size(box, box),
            cornerRadius = CornerRadius(r, r),
            blendMode = BlendMode.Clear,
        )
        val cLen = 30.dp.toPx()
        val stroke = Stroke(width = 3.5.dp.toPx(), cap = StrokeCap.Round)
        val arm = Path().apply {
            // Top-left
            moveTo(left, top + cLen); lineTo(left, top + r); quadraticTo(left, top, left + r, top); lineTo(left + cLen, top)
            // Top-right
            moveTo(left + box - cLen, top); lineTo(left + box - r, top); quadraticTo(left + box, top, left + box, top + r); lineTo(left + box, top + cLen)
            // Bottom-right
            moveTo(left + box, top + box - cLen); lineTo(left + box, top + box - r); quadraticTo(left + box, top + box, left + box - r, top + box); lineTo(left + box - cLen, top + box)
            // Bottom-left
            moveTo(left + cLen, top + box); lineTo(left + r, top + box); quadraticTo(left, top + box, left, top + box - r); lineTo(left, top + box - cLen)
        }
        drawPath(arm, GeckoGreen, style = stroke)
    }
}

/** W23: Modal sheet with multi-line URI input, Paste chip, and strict validation on Continue. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PastePaymentLinkSheet(
    network: Network,
    onContinue: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var text by remember { mutableStateOf("") }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = SurfaceCard,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 24.dp).padding(bottom = 24.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Paste payment link", color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                IconButton(onClick = onDismiss) {
                    GeckoIcon(GeckoSymbol.CLOSE, TextSecondary, size = 24.dp, contentDescription = "Close")
                }
            }
            Spacer(Modifier.height(12.dp))
            Box(Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = { Text("solana:…", color = TextDisabled, fontFamily = FontFamily.Monospace, fontSize = 13.sp) },
                    minLines = 3,
                    maxLines = 4,
                    shape = RoundedCornerShape(16.dp),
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
                Surface(
                    shape = CircleShape,
                    color = SurfaceCard,
                    border = BorderStroke(1.dp, BorderSubtle),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(10.dp)
                        .clip(CircleShape)
                        .clickable {
                            val clip = (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                                .primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
                            if (!clip.isNullOrEmpty()) text = clip
                        },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        GeckoIcon(GeckoSymbol.CONTENT_PASTE, TextPrimary, size = 15.dp)
                        Text("Paste", color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = "Only Solana Pay USDC requests on ${if (network == Network.MAINNET) "Mainnet" else "Devnet"} are accepted.",
                color = TextSecondary,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(20.dp))
            Button(
                onClick = { onContinue(text) },
                enabled = text.isNotBlank(),
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = GeckoGreen,
                    contentColor = GeckoOnGreen,
                    disabledContainerColor = SurfaceElevated,
                    disabledContentColor = TextDisabled,
                ),
            ) { Text("Continue", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
            Spacer(Modifier.height(6.dp))
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                Text("Cancel", color = TextSecondary, fontSize = 14.sp)
            }
        }
    }
}

/** W25–W2A: Specific bottom sheets for every link validation and resolve failure. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LinkErrorSheet(
    error: PayLink.LinkError,
    appNetwork: Network,
    onScanAgain: () -> Unit,
    onPasteInstead: () -> Unit,
    onRetryOffline: () -> Unit,
    onOpenSettings: () -> Unit,
    onClose: () -> Unit,
) {
    val currentNetName = if (appNetwork == Network.MAINNET) "Mainnet" else "Devnet"
    val otherNetName = if (appNetwork == Network.MAINNET) "Devnet" else "Mainnet"

    val title: String
    val body: String
    val primaryLabel: String
    val secondaryLabel: String
    val primaryAction: () -> Unit
    val secondaryAction: () -> Unit

    when (error.kind) {
        PayLink.ErrorSheetKind.UNSUPPORTED_QR -> {
            title = "Unsupported QR"
            body = error.message
            primaryLabel = "Scan again"; primaryAction = onScanAgain
            secondaryLabel = "Paste a link instead"; secondaryAction = onPasteInstead
        }
        PayLink.ErrorSheetKind.WRONG_NETWORK -> {
            title = "Different network"
            body = "This payment is for $otherNetName, but GeckoTap is set to $currentNetName. Switch the network in Settings, then scan again."
            primaryLabel = "Scan again"; primaryAction = onScanAgain
            secondaryLabel = "Open Settings"; secondaryAction = onOpenSettings
        }
        PayLink.ErrorSheetKind.EXPIRED -> {
            title = "Request expired"
            body = "This payment request has expired. Nothing was sent. Ask the merchant for a new request."
            primaryLabel = "Scan again"; primaryAction = onScanAgain
            secondaryLabel = "Close"; secondaryAction = onClose
        }
        PayLink.ErrorSheetKind.NO_LONGER_OPEN -> {
            title = "Request no longer open"
            body = "This request was already paid or closed. Nothing was sent. Ask the merchant for a new request."
            primaryLabel = "Scan again"; primaryAction = onScanAgain
            secondaryLabel = "Close"; secondaryAction = onClose
        }
        PayLink.ErrorSheetKind.OFFLINE -> {
            title = "You are offline"
            body = error.message
            primaryLabel = "Try again"; primaryAction = onRetryOffline
            secondaryLabel = "Close"; secondaryAction = onClose
        }
        PayLink.ErrorSheetKind.TERMS_MISMATCH -> {
            title = "Request does not match"
            body = "This reference was already used with different terms. Do not pay. Ask the merchant for a new request."
            primaryLabel = "Scan again"; primaryAction = onScanAgain
            secondaryLabel = "Close"; secondaryAction = onClose
        }
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onClose,
        sheetState = sheetState,
        containerColor = SurfaceCard,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 24.dp).padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Hero icon matching W25–W2A
            Box(Modifier.size(72.dp), contentAlignment = Alignment.Center) {
                when (error.kind) {
                    PayLink.ErrorSheetKind.UNSUPPORTED_QR -> {
                        Box(Modifier.size(72.dp).background(SurfaceElevated, CircleShape), contentAlignment = Alignment.Center) {
                            GeckoIcon(GeckoSymbol.QR_CODE_2, TextSecondary, size = 34.dp)
                        }
                        Box(
                            Modifier.align(Alignment.BottomEnd).size(24.dp).background(ErrorContainer, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) { GeckoIcon(GeckoSymbol.CLOSE, ErrorRed, size = 14.dp) }
                    }
                    PayLink.ErrorSheetKind.WRONG_NETWORK ->
                        Box(Modifier.size(72.dp).background(WarnContainer, CircleShape), contentAlignment = Alignment.Center) {
                            GeckoIcon(GeckoSymbol.SWAP_HORIZ, WarnAmber, size = 34.dp)
                        }
                    PayLink.ErrorSheetKind.EXPIRED ->
                        Box(Modifier.size(72.dp).background(SurfaceElevated, CircleShape), contentAlignment = Alignment.Center) {
                            GeckoIcon(GeckoSymbol.SCHEDULE, TextSecondary, size = 32.dp)
                        }
                    PayLink.ErrorSheetKind.NO_LONGER_OPEN ->
                        Box(Modifier.size(72.dp).background(SurfaceElevated, CircleShape), contentAlignment = Alignment.Center) {
                            GeckoIcon(GeckoSymbol.BLOCK, TextSecondary, size = 32.dp)
                        }
                    PayLink.ErrorSheetKind.OFFLINE ->
                        Box(Modifier.size(72.dp).background(WarnContainer, CircleShape), contentAlignment = Alignment.Center) {
                            GeckoIcon(GeckoSymbol.WIFI_OFF, WarnAmber, size = 34.dp)
                        }
                    PayLink.ErrorSheetKind.TERMS_MISMATCH ->
                        Box(Modifier.size(72.dp).background(ErrorContainer, CircleShape), contentAlignment = Alignment.Center) {
                            GeckoIcon(GeckoSymbol.GPP_MAYBE, ErrorRed, size = 34.dp)
                        }
                }
            }
            Spacer(Modifier.height(18.dp))
            Text(title, color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(10.dp))
            Text(body, color = TextSecondary, fontSize = 14.sp, lineHeight = 20.sp, textAlign = TextAlign.Center)
            if (error.kind == PayLink.ErrorSheetKind.WRONG_NETWORK) {
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Surface(shape = CircleShape, color = SurfaceElevated, border = BorderStroke(1.dp, BorderSubtle)) {
                        Text("Request: $otherNetName", color = TextSecondary, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                    }
                    Surface(shape = CircleShape, color = SurfaceElevated, border = BorderStroke(1.dp, BorderSubtle)) {
                        Text("App: $currentNetName", color = TextSecondary, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                    }
                }
            }
            Spacer(Modifier.height(26.dp))
            Button(
                onClick = primaryAction,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
            ) { Text(primaryLabel, fontSize = 15.sp, fontWeight = FontWeight.Bold) }
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = secondaryAction, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                Text(secondaryLabel, color = TextSecondary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun CameraPreview(
    flashOn: Boolean,
    paused: Boolean,
    onText: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val currentOnText by rememberUpdatedState(onText)
    val currentPaused by rememberUpdatedState(paused)
    val executor = remember { Executors.newSingleThreadExecutor() }
    val view = remember { PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }
    var camera by remember { mutableStateOf<Camera?>(null) }

    LaunchedEffect(camera, flashOn) {
        runCatching { camera?.cameraControl?.enableTorch(flashOn) }
    }

    DisposableEffect(owner) {
        val future = ProcessCameraProvider.getInstance(context)
        var provider: ProcessCameraProvider? = null
        var lastText: String? = null
        var lastAt = 0L
        future.addListener({
            try {
                val p = future.get().also { provider = it }
                val preview = Preview.Builder().build().also { it.surfaceProvider = view.surfaceProvider }
                val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                analysis.setAnalyzer(executor) { image: ImageProxy ->
                    try {
                        if (!currentPaused) {
                            val plane = image.planes[0]
                            val buf = plane.buffer
                            val stride = plane.rowStride
                            val data = ByteArray(stride * image.height)
                            buf.get(data, 0, minOf(buf.remaining(), data.size))
                            val found = QrDecoder.decode(data, image.width, image.height, stride)
                            val now = System.currentTimeMillis()
                            if (found != null && (found != lastText || now - lastAt > 2_000)) {
                                lastText = found; lastAt = now
                                view.post { currentOnText(found) }
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "frame skipped: ${e::class.simpleName}")
                    } finally {
                        image.close()
                    }
                }
                p.unbindAll()
                camera = p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (e: Exception) {
                Log.w(TAG, "camera unavailable: ${e::class.simpleName}")
            }
        }, ContextCompat.getMainExecutor(context))
        onDispose { provider?.unbindAll(); executor.shutdown() }
    }
    AndroidView(factory = { view }, modifier = modifier)
}
