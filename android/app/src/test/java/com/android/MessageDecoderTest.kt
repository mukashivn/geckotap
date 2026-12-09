package com.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageDecoderTest {
    private val hex: (ByteArray) -> String = { b -> b.joinToString("") { "%02x".format(it) } }

    private fun memo(payerByte: Byte = 1, hashByte: Byte = 3) = V0Message.memoMessage(
        ByteArray(32) { payerByte }, ByteArray(32) { 2 }, ByteArray(32) { hashByte }, "hi".encodeToByteArray(),
    )

    @Test
    fun decode_v0MemoMessage() {
        val d = MessageDecoder.decode(memo())
        assertEquals(0, d.version)
        assertEquals(MessageDecoder.Header(1, 0, 1), d.header)
        assertEquals(2, d.staticKeys.size)
        assertArrayEquals(ByteArray(32) { 3 }, d.recentBlockhash)
        assertEquals(1, d.instructions.size)
        assertEquals(1, d.instructions[0].programIdIndex)
        assertEquals(listOf(0), d.instructions[0].accountIndexes)
        assertArrayEquals("hi".encodeToByteArray(), d.instructions[0].data)
        assertTrue(d.lookups.isEmpty())
    }

    @Test
    fun decode_legacyMessage() {
        val v0 = memo()
        // legacy = v0 without prefix byte and without trailing ALT count
        val legacy = v0.copyOfRange(1, v0.size - 1)
        val d = MessageDecoder.decode(legacy)
        assertNull(d.version)
        assertEquals(1, d.instructions.size)
    }

    @Test
    fun decode_v0WithLookupTable() {
        val base = memo()
        val withAlt = base.copyOfRange(0, base.size - 1) +
            byteArrayOf(1) + ByteArray(32) { 7 } + byteArrayOf(2, 0, 5) + byteArrayOf(1, 9)
        val d = MessageDecoder.decode(withAlt)
        assertEquals(1, d.lookups.size)
        assertEquals(listOf(0, 5), d.lookups[0].writableIndexes)
        assertEquals(listOf(9), d.lookups[0].readonlyIndexes)
    }

    @Test(expected = IllegalArgumentException::class)
    fun decode_rejectsTrailingBytes() {
        MessageDecoder.decode(memo() + byteArrayOf(0))
    }

    @Test
    fun diff_detectsBlockhashChange() {
        val a = MessageDecoder.decode(memo(hashByte = 3))
        val b = MessageDecoder.decode(memo(hashByte = 4))
        val d = MessageDecoder.diff(a, b, hex)
        assertEquals(1, d.size)
        assertTrue(d[0].startsWith("blockhash"))
    }

    @Test
    fun diff_identicalIsEmpty() {
        val a = MessageDecoder.decode(memo())
        assertTrue(MessageDecoder.diff(a, a, hex).isEmpty())
    }
}
