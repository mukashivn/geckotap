package com.android

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T025: camera-decoded text, pasted text and external-intent URIs must reach the same strict validation. */
class ScanParityTest {
    private val merchant = "7RC8rc3AXNVZ45yyyPkoMTbQetBFfsZwNpoPDz8QUvN2"
    private val reference = "BLfsUufPqwHpTP8fkxLXGd8DrAoopAi3BEEQ8G6dubjC"
    private val devUsdc = SolanaPay.USDC.getValue(SolanaPay.Network.DEVNET).mint
    private val good = "solana:$merchant?amount=0.10&spl-token=$devUsdc&reference=$reference"

    /** Renders [text] as a QR and returns 8-bit luminance, as a camera Y plane would deliver it. */
    private fun qrLuminance(text: String): Triple<ByteArray, Int, Int> {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 400, 400, mapOf(EncodeHintType.MARGIN to 4))
        val y = ByteArray(m.width * m.height) { i -> if (m[i % m.width, i / m.width]) 0 else 255.toByte() }
        return Triple(y, m.width, m.height)
    }

    @Test
    fun allSourcesGiveIdenticalValidResult() {
        val paste = PayLink.fromInput(PayLink.Source.PASTE, "  $good \n", Network.DEVNET)
        val camera = PayLink.fromInput(PayLink.Source.CAMERA, good, Network.DEVNET)
        val intent = PayLink.fromInput(PayLink.Source.INTENT, good, Network.DEVNET)
        assertTrue(paste is PayLink.Result.Valid)
        assertEquals(paste, camera)
        assertEquals(paste, intent)
    }

    @Test
    fun allSourcesGiveIdenticalRejection() {
        val bad = "solana:$merchant?amount=0.1234567&spl-token=$devUsdc&reference=$reference"
        val results = PayLink.Source.entries.map { PayLink.fromInput(it, bad, Network.DEVNET) }
        assertEquals("BAD_AMOUNT", (results[0] as PayLink.Result.Invalid).code)
        results.forEach { assertEquals(results[0], it) }
    }

    @Test
    fun nullOrBlankIntentDataIsRejectedNotIgnored() {
        assertEquals("EMPTY", (PayLink.fromInput(PayLink.Source.INTENT, null, Network.DEVNET) as PayLink.Result.Invalid).code)
        assertEquals("EMPTY", (PayLink.fromInput(PayLink.Source.CAMERA, "  ", Network.DEVNET) as PayLink.Result.Invalid).code)
    }

    @Test
    fun nonSolanaQrIsRejectedLikePaste() {
        val web = "https://example.com/pay"
        val c = PayLink.fromInput(PayLink.Source.CAMERA, web, Network.DEVNET)
        assertEquals("NOT_SOLANA_URL", (c as PayLink.Result.Invalid).code)
        assertEquals(c, PayLink.fromInput(PayLink.Source.PASTE, web, Network.DEVNET))
    }

    @Test
    fun qrDecoderReadsLuminanceAndFeedsSameValidation() {
        val (y, w, h) = qrLuminance(good)
        val text = QrDecoder.decode(y, w, h)
        assertEquals(good, text)
        assertEquals(
            PayLink.fromInput(PayLink.Source.PASTE, good, Network.DEVNET),
            PayLink.fromInput(PayLink.Source.CAMERA, text, Network.DEVNET),
        )
    }

    @Test
    fun qrDecoderReturnsNullWhenNoCode() {
        val blank = ByteArray(200 * 200) { 128.toByte() }
        assertNull(QrDecoder.decode(blank, 200, 200))
    }

    @Test
    fun qrDecoderHandlesRowPaddedFrames() {
        val (y, w, h) = qrLuminance(good)
        val stride = w + 16
        val padded = ByteArray(stride * h) { 0 }
        for (r in 0 until h) System.arraycopy(y, r * w, padded, r * stride, w)
        assertEquals(good, QrDecoder.decode(padded, w, h, rowStride = stride))
    }

    @Test
    fun linkErrorsMapToExpectedSheets() {
        assertEquals(PayLink.ErrorSheetKind.WRONG_NETWORK, PayLink.classifyError("WRONG_NETWORK", "x").kind)
        assertEquals(PayLink.ErrorSheetKind.EXPIRED, PayLink.classifyError("INVOICE_EXPIRED", "x").kind)
        assertEquals(PayLink.ErrorSheetKind.NO_LONGER_OPEN, PayLink.classifyError("INVOICE_NOT_OPEN", "x").kind)
        assertEquals(PayLink.ErrorSheetKind.OFFLINE, PayLink.classifyError("OFFLINE", "x").kind)
        assertEquals(PayLink.ErrorSheetKind.TERMS_MISMATCH, PayLink.classifyError("TERMS_MISMATCH", "x").kind)
        assertEquals(PayLink.ErrorSheetKind.UNSUPPORTED_QR, PayLink.classifyError("NOT_SOLANA_URL", "x").kind)
    }
}
