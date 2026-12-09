package com.android

/**
 * Decoder for Solana legacy and v0 messages (Phase 0 POC).
 * Used to verify what a wallet actually signed versus what the app sent.
 */
object MessageDecoder {
    data class Header(val numRequiredSignatures: Int, val numReadonlySigned: Int, val numReadonlyUnsigned: Int)
    data class Instruction(val programIdIndex: Int, val accountIndexes: List<Int>, val data: ByteArray)
    data class Lookup(val tableKey: ByteArray, val writableIndexes: List<Int>, val readonlyIndexes: List<Int>)
    data class Decoded(
        val version: Int?, // null = legacy
        val header: Header,
        val staticKeys: List<ByteArray>,
        val recentBlockhash: ByteArray,
        val instructions: List<Instruction>,
        val lookups: List<Lookup>,
    )

    private class Reader(val b: ByteArray) {
        var i = 0
        fun u8(): Int {
            require(i < b.size) { "truncated at $i" }
            return b[i++].toInt() and 0xFF
        }
        fun bytes(n: Int): ByteArray {
            require(n >= 0 && i + n <= b.size) { "truncated: need $n at $i" }
            return b.copyOfRange(i, i + n).also { i += n }
        }
        fun compactU16(): Int {
            var value = 0
            var shift = 0
            for (k in 0 until 3) {
                val x = u8()
                value = value or ((x and 0x7F) shl shift)
                if (x and 0x80 == 0) return value
                shift += 7
            }
            error("compact-u16 too long")
        }
    }

    fun decode(message: ByteArray): Decoded {
        val r = Reader(message)
        val first = r.u8()
        val version: Int?
        val numReq: Int
        if (first and 0x80 != 0) {
            version = first and 0x7F
            require(version == 0) { "unsupported message version $version" }
            numReq = r.u8()
        } else {
            version = null
            numReq = first
        }
        val header = Header(numReq, r.u8(), r.u8())
        val keys = List(r.compactU16()) { r.bytes(32) }
        val blockhash = r.bytes(32)
        val ixs = List(r.compactU16()) {
            val program = r.u8()
            val accounts = List(r.compactU16()) { r.u8() }
            Instruction(program, accounts, r.bytes(r.compactU16()))
        }
        val lookups = if (version == null) emptyList() else List(r.compactU16()) {
            val key = r.bytes(32)
            val w = List(r.compactU16()) { r.u8() }
            val ro = List(r.compactU16()) { r.u8() }
            Lookup(key, w, ro)
        }
        require(r.i == message.size) { "trailing bytes: ${message.size - r.i}" }
        return Decoded(version, header, keys, blockhash, ixs, lookups)
    }

    /** Human-readable summary; keys rendered with the supplied base58 encoder. */
    fun describe(d: Decoded, b58: (ByteArray) -> String): String = buildString {
        append("ver=").append(d.version?.toString() ?: "legacy")
        append(" hdr=").append("${d.header.numRequiredSignatures}/${d.header.numReadonlySigned}/${d.header.numReadonlyUnsigned}")
        append(" bh=").append(b58(d.recentBlockhash).take(6))
        append(" keys=").append(d.staticKeys.joinToString(",") { b58(it).take(6) })
        append(" ixs=").append(d.instructions.joinToString(";") { ix ->
            val prog = d.staticKeys.getOrNull(ix.programIdIndex)?.let { b58(it).take(6) } ?: "#${ix.programIdIndex}"
            "$prog${ix.accountIndexes}:${ix.data.size}B"
        })
        append(" alts=").append(d.lookups.size)
    }

    /** Field-level differences between two decoded messages. */
    fun diff(a: Decoded, b: Decoded, b58: (ByteArray) -> String): List<String> = buildList {
        if (a.version != b.version) add("version ${a.version} -> ${b.version}")
        if (a.header != b.header) add("header ${a.header} -> ${b.header}")
        if (!a.recentBlockhash.contentEquals(b.recentBlockhash)) add("blockhash ${b58(a.recentBlockhash).take(6)} -> ${b58(b.recentBlockhash).take(6)}")
        val ak = a.staticKeys.map(b58)
        val bk = b.staticKeys.map(b58)
        if (ak != bk) {
            (bk - ak.toSet()).forEach { add("+key ${it.take(8)}") }
            (ak - bk.toSet()).forEach { add("-key ${it.take(8)}") }
            if (ak.toSet() == bk.toSet()) add("keys reordered")
        }
        fun render(d: Decoded, ix: Instruction) =
            "${d.staticKeys.getOrNull(ix.programIdIndex)?.let(b58)?.take(8)}" +
                "${ix.accountIndexes.map { d.staticKeys.getOrNull(it)?.let(b58)?.take(4) ?: "#$it" }}" +
                ":" + ix.data.joinToString("") { "%02x".format(it) }.take(24)
        val ai = a.instructions.map { render(a, it) }
        val bi = b.instructions.map { render(b, it) }
        if (ai != bi) {
            add("ixs ${ai.size} -> ${bi.size}")
            bi.forEachIndexed { idx, s -> if (s !in ai) add("+ix[$idx] $s") }
            ai.forEachIndexed { idx, s -> if (s !in bi) add("-ix[$idx] $s") }
        }
        if (a.lookups.size != b.lookups.size) add("alts ${a.lookups.size} -> ${b.lookups.size}")
    }
}
