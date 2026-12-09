package com.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class V0MessageTest {
    @Test
    fun compactU16_encodesKnownVectors() {
        assertArrayEquals(byteArrayOf(0x00), V0Message.compactU16(0))
        assertArrayEquals(byteArrayOf(0x7F), V0Message.compactU16(127))
        assertArrayEquals(byteArrayOf(0x80.toByte(), 0x01), V0Message.compactU16(128))
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0x7F), V0Message.compactU16(16383))
        assertArrayEquals(byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x01), V0Message.compactU16(16384))
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0x03), V0Message.compactU16(65535))
    }

    @Test
    fun memoMessage_layout() {
        val payer = ByteArray(32) { 1 }
        val program = ByteArray(32) { 2 }
        val hash = ByteArray(32) { 3 }
        val memo = "hi".encodeToByteArray()
        val m = V0Message.memoMessage(payer, program, hash, memo)
        assertEquals(0x80.toByte(), m[0])
        assertArrayEquals(byteArrayOf(1, 0, 1), m.copyOfRange(1, 4))
        assertEquals(2.toByte(), m[4])
        assertArrayEquals(payer, m.copyOfRange(5, 37))
        assertArrayEquals(program, m.copyOfRange(37, 69))
        assertArrayEquals(hash, m.copyOfRange(69, 101))
        // ix count, programIdIndex, acct len, acct idx, data len, data..., ALT count
        assertArrayEquals(byteArrayOf(1, 1, 1, 0, 2, 'h'.code.toByte(), 'i'.code.toByte(), 0), m.copyOfRange(101, m.size))
    }

    @Test
    fun unsignedTransaction_roundTrips() {
        val msg = V0Message.memoMessage(ByteArray(32), ByteArray(32), ByteArray(32), byteArrayOf(9))
        val tx = V0Message.unsignedTransaction(msg)
        assertEquals(1 + 64 + msg.size, tx.size)
        val parsed = V0Message.parseTransaction(tx)
        assertEquals(1, parsed.signatures.size)
        assertArrayEquals(ByteArray(64), parsed.signatures[0])
        assertArrayEquals(msg, parsed.message)
    }
}
