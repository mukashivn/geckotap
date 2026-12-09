package com.android

import android.Manifest
import android.content.pm.PackageManager
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.android.ui.theme.TextMuted
import java.util.concurrent.Executors

private const val TAG = "ScanScreen"

/**
 * Scan screen (design C1): live camera, plus a paste fallback. Camera and paste both go through
 * [PayLink.fromInput]; only a link that passes strict validation is handed to [onValid].
 */
@Composable
fun ScanScreen(
    network: Network,
    initialError: String?,
    onValid: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    var asked by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it; asked = true }
    LaunchedEffect(Unit) { if (!granted) launcher.launch(Manifest.permission.CAMERA) }

    var error by remember { mutableStateOf(initialError) }
    var pasting by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    val currentOnValid by rememberUpdatedState(onValid)

    fun handle(source: PayLink.Source, raw: String?) {
        when (val r = PayLink.fromInput(source, raw, network)) {
            is PayLink.Result.Valid -> { error = null; currentOnValid(raw.orEmpty().trim()) }
            is PayLink.Result.Invalid -> error = r.message
        }
    }

    Column(modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp)) {
        NetworkBadge(network)
        Text("Scan to pay", fontSize = 24.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 4.dp))
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Point the camera at a GeckoTap or Solana Pay QR code.", color = TextMuted, modifier = Modifier.padding(top = 8.dp))
            if (granted) {
                Box(Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface)) {
                    CameraPreview(onText = { handle(PayLink.Source.CAMERA, it) }, modifier = Modifier.fillMaxWidth().aspectRatio(1f))
                }
            } else {
                Panel {
                    Text("Camera access is off", fontWeight = FontWeight.Medium)
                    Text(
                        if (asked) "Allow the camera in system settings to scan, or paste a payment link instead."
                        else "GeckoTap needs the camera only to read payment QR codes. You can paste a link instead.",
                        color = TextMuted, fontSize = 12.sp,
                    )
                    if (!asked || !granted) OutlinedButton(onClick = { launcher.launch(Manifest.permission.CAMERA) }, modifier = Modifier.fillMaxWidth()) { Text("Allow camera") }
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (pasting || !granted) {
                OutlinedTextField(
                    value = text, onValueChange = { text = it }, label = { Text("Solana Pay link") }, minLines = 2, maxLines = 4,
                    supportingText = { Text("Paste a solana: link for a USDC payment") }, modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        // Sticky actions (design: CTAs stay at the bottom while content scrolls).
        Column(Modifier.fillMaxWidth().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (pasting || !granted) {
                Button(onClick = { handle(PayLink.Source.PASTE, text) }, enabled = text.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Continue") }
            } else {
                Button(onClick = { pasting = true }, modifier = Modifier.fillMaxWidth()) { Text("Paste payment link") }
            }
            OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("Back") }
        }
    }
}

@Composable
private fun CameraPreview(onText: (String) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val currentOnText by rememberUpdatedState(onText)
    val executor = remember { Executors.newSingleThreadExecutor() }
    val view = remember { PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }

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
                        val plane = image.planes[0]
                        val buf = plane.buffer
                        val stride = plane.rowStride
                        val data = ByteArray(stride * image.height)
                        buf.get(data, 0, minOf(buf.remaining(), data.size))
                        val found = QrDecoder.decode(data, image.width, image.height, stride)
                        val now = System.currentTimeMillis()
                        // Same code stays in view: report once every 2 s, not once per frame.
                        if (found != null && (found != lastText || now - lastAt > 2_000)) {
                            lastText = found; lastAt = now
                            view.post { currentOnText(found) }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "frame skipped: ${e::class.simpleName}")
                    } finally {
                        image.close()
                    }
                }
                p.unbindAll()
                p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (e: Exception) {
                Log.w(TAG, "camera unavailable: ${e::class.simpleName}")
            }
        }, ContextCompat.getMainExecutor(context))
        onDispose { provider?.unbindAll(); executor.shutdown() }
    }
    AndroidView(factory = { view }, modifier = modifier)
}
