package com.android

import java.io.ByteArrayOutputStream

/**
 * Minimal Solana v0 message builder for Phase 0 POC (T03).
 * Supports static account keys only (no address lookup tables).
 */
object V0Message {
    const val MEMO_PROGRAM_ID = "MemoSq4gqABAXKb96qnH8TysNcWxMyWCqXgDLGmfcHr"

    fun compactU16(value: Int): ByteArray {
        require(value in 0..0xFFFF) { "compact-u16 out of range: $value" }
        val out = ByteArrayOutputStream()
        var v = value
        while (true) {
            val b = v and 0x7F
            v = v ushr 7
            if (v == 0) {
                out.write(b); break
            }
            out.write(b or 0x80)
        }
        return out.toByteArray()
    }

    /**
     * Single memo instruction with fee payer as the only signer.
     * Accounts: [payer (signer, writable), memo program (readonly, unsigned)].
     */
    fun memoMessage(payer: ByteArray, memoProgram: ByteArray, recentBlockhash: ByteArray, memo: ByteArray): ByteArray {
        require(payer.size == 32 && memoProgram.size == 32 && recentBlockhash.size == 32)
        val out = ByteArrayOutputStream()
        out.write(0x80) // version prefix: v0
        out.write(1) // numRequiredSignatures
        out.write(0) // numReadonlySignedAccounts
        out.write(1) // numReadonlyUnsignedAccounts
        out.write(compactU16(2))
        out.write(payer)
        out.write(memoProgram)
        out.write(recentBlockhash)
        out.write(compactU16(1)) // instruction count
        out.write(1) // programIdIndex = memo program
        out.write(compactU16(1)); out.write(0) // accounts: [payer]
        out.write(compactU16(memo.size)); out.write(memo)
        out.write(compactU16(0)) // address table lookups
        return out.toByteArray()
    }

    /** Unsigned transaction: one zeroed signature slot + message. */
    fun unsignedTransaction(message: ByteArray, numSignatures: Int = 1): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(compactU16(numSignatures))
        out.write(ByteArray(64 * numSignatures))
        out.write(message)
        return out.toByteArray()
    }

    data class Parsed(val signatures: List<ByteArray>, val message: ByteArray)

    fun parseTransaction(tx: ByteArray): Parsed {
        var i = 0
        var count = 0
        var shift = 0
        while (true) {
            val b = tx[i++].toInt() and 0xFF
            count = count or ((b and 0x7F) shl shift)
            if (b and 0x80 == 0) break
            shift += 7
        }
        val sigs = (0 until count).map { tx.copyOfRange(i + 64 * it, i + 64 * (it + 1)) }
        return Parsed(sigs, tx.copyOfRange(i + 64 * count, tx.size))
    }
}
