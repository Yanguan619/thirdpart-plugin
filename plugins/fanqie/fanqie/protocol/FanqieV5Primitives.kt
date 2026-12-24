package com.dsh.vbz.plugin.fanqie.protocol

import java.io.ByteArrayOutputStream

/** V5 播放签名的底层线协议原语：protobuf、hash_f13、xmxor、AesV5、helios。 */
internal object FanqieV5Primitives {
    const val APP_ID = 8662L
    const val LICENSE = 646_637_794L
    const val VERSION_NAME = "7.4.3.32"
    const val CHANNEL = "vivo_8662_64"

    val signKey: ByteArray = intArrayOf(
        0xb2, 0x3c, 0x2a, 0x47, 0x0a, 0x20, 0xd1, 0x05,
        0xdc, 0x3f, 0x8c, 0x44, 0x38, 0xf8, 0x27, 0x2e,
        0xd4, 0x6d, 0x6c, 0x89, 0xff, 0xdc, 0xde, 0xdd,
        0x51, 0x08, 0x69, 0x8d, 0x26, 0xe9, 0x48, 0x9d
    ).map { it.toByte() }.toByteArray()

    sealed interface PField {
        data class Sint(val value: Long) : PField
        data class Bytes(val value: ByteArray) : PField
        data class Float32(val value: Float) : PField
    }

    data class ProtoField(val tag: Int, val field: PField)

    fun sint(tag: Int, value: Long) = ProtoField(tag, PField.Sint(value))
    fun text(tag: Int, value: String) = ProtoField(tag, PField.Bytes(value.encodeToByteArray()))
    fun bytes(tag: Int, value: ByteArray) = ProtoField(tag, PField.Bytes(value))
    fun f32(tag: Int, value: Float) = ProtoField(tag, PField.Float32(value))

    fun le32(value: Int): ByteArray = byteArrayOf(
        value.toByte(),
        (value ushr 8).toByte(),
        (value ushr 16).toByte(),
        (value ushr 24).toByte()
    )

    fun be32(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(),
        (value ushr 16).toByte(),
        (value ushr 8).toByte(),
        value.toByte()
    )

    private fun varint(value0: Long, out: ByteArrayOutputStream) {
        var value = value0
        while (value > 0x7fL) {
            out.write(((value and 0x7fL) or 0x80L).toInt())
            value = value ushr 7
        }
        out.write((value and 0x7fL).toInt())
    }

    private fun zigzag(value: Long): Long = (value shl 1) xor (value shr 63)

    fun proto(fields: List<ProtoField>): ByteArray {
        val out = ByteArrayOutputStream()
        for (pf in fields) {
            when (val f = pf.field) {
                is PField.Sint -> {
                    varint((pf.tag.toLong() shl 3), out)
                    varint(zigzag(f.value), out)
                }
                is PField.Bytes -> {
                    if (f.value.isEmpty()) continue
                    varint((pf.tag.toLong() shl 3) or 2L, out)
                    varint(f.value.size.toLong(), out)
                    out.write(f.value)
                }
                is PField.Float32 -> {
                    varint((pf.tag.toLong() shl 3) or 5L, out)
                    val bits = java.lang.Float.floatToRawIntBits(f.value)
                    out.write(le32(bits))
                }
            }
        }
        return out.toByteArray()
    }

    fun getIv(initial: Int, data: ByteArray): Int {
        var value = initial
        for (index in data.indices) {
            val byte = data[index].toInt() and 0xFF
            value = if (index and 1 == 0) {
                (value ushr 4) xor value xor (value shl 6) xor byte
            } else {
                ((value ushr 7) xor value xor (byte or (value shl 12))).inv()
            }
        }
        return value
    }

    fun branchIv(queryHash: ByteArray, bodyMd5: ByteArray, ts: Int): Int {
        var step = getIv(0x2023_0928, queryHash)
        step = getIv(step, bodyMd5)
        return getIv(step, le32(ts))
    }

    private fun sumMd5(data: ByteArray): Int {
        var check = 0x2022_0420
        for (index in 0 until 12) {
            val byte = data[index].toInt() and 0xFF
            val shift = if (index and 1 == 0) 3 else 5
            val temp = (check ushr shift) xor check
            check = if (index and 1 == 0) {
                byte xor (check shl 7)
            } else {
                (byte or (check shl 11)).inv()
            }
            check = check xor temp
        }
        return (check or 4) xor 0x0100_0000
    }

    fun hashF13V5(queryHash: ByteArray, bodyMd5: ByteArray, ts: Int): ByteArray {
        val seed = 0x9d4a_97c2.toInt()
        val rounds = intArrayOf(96, 1, 3, 4, 0, 6, 5, 2, 0, 7, 7)
        val initialBase = intArrayOf(
            0x7aba_4fc8, 0x6716_6507, 0x6403_fa00, 0x340f_512f,
            984_304_912, 3_005_047_866.toInt(), 2_874_125_293.toInt(), 2_152_413_264.toInt()
        )
        val count = seed + ts
        val table = IntArray(64) {
            Integer.rotateRight(FanqieV5Tables.hashTable[it], (count + 1) and 255)
        }
        val shift = (count + 2) and 7
        val pad = ByteArray(4)
        val padSeed = intArrayOf(0xfa, 0x45, 0x61, 0xd7)
        for (index in padSeed.indices) {
            pad[index] = ((padSeed[index] or (padSeed[index] shl 8)) ushr shift).toByte()
        }
        val data = ByteArrayOutputStream(64).apply {
            write(queryHash)
            write(bodyMd5)
            write(le32(ts))
            write(pad)
            write(byteArrayOf(0, 0, 0, 0, 0, 0, 0x01, 0xa0.toByte()))
        }.toByteArray()
        val words = ArrayList<Int>(128)
        for (i in 0 until 16) {
            val off = i * 4
            words += ((data[off].toInt() and 0xFF) shl 24) or
                ((data[off + 1].toInt() and 0xFF) shl 16) or
                ((data[off + 2].toInt() and 0xFF) shl 8) or
                (data[off + 3].toInt() and 0xFF)
        }
        for (index in 0 until 112) {
            val x = words[index + 1]
            val y = words[index + 14]
            val value = words[index] + words[index + 9] +
                (Integer.rotateLeft(x, 14) xor Integer.rotateLeft(x, 25) xor (x ushr 3)) +
                (Integer.rotateLeft(y, 13) xor Integer.rotateLeft(y, 15) xor (y ushr 10))
            words += value
        }
        val initial = IntArray(8) { Integer.rotateRight(initialBase[it], count) }
        val state = initial.copyOf()
        for (index in 0 until rounds[0]) {
            val base = seed + index
            val n1 = ((state[rounds[3]] xor state[rounds[4]]) and state[rounds[1]]) xor state[rounds[3]]
            val x = state[rounds[1]]
            val n2 = Integer.rotateLeft(x, 26) xor Integer.rotateLeft(x, 21) xor Integer.rotateLeft(x, 7)
            val n4 = words[base and 127] + n1 + n2 + table[base and 63] + state[rounds[5]]
            val y = state[rounds[2]]
            val n5 = Integer.rotateLeft(y, 30) xor Integer.rotateLeft(y, 19) xor Integer.rotateLeft(y, 10)
            val n6 = (y and state[rounds[6]]) or ((y or state[rounds[6]]) and state[rounds[7]])
            val old = state[rounds[9]]
            val last = state[7]
            for (i in 7 downTo 1) state[i] = state[i - 1]
            state[0] = last
            state[rounds[10]] = n5 + n6 + n4
            state[rounds[8]] = old + n4
        }
        val expanded = ByteArray(32)
        for (index in state.indices) {
            val encoded = be32(state[index] + initial[index])
            System.arraycopy(encoded, 0, expanded, index * 4, 4)
        }
        val folded = ByteArray(16) { (expanded[it].toInt() xor expanded[it + 16].toInt()).toByte() }
        val out = ByteArray(20)
        System.arraycopy(folded, 0, out, 0, 16)
        System.arraycopy(le32(sumMd5(folded) or 0x20), 0, out, 16, 4)
        return out
    }

    fun xmxor(data: ByteArray, key: ByteArray): ByteArray {
        val length = data.size
        val encoded = ByteArray(length)
        for (index in data.indices) {
            val at = (index * 4) and 28
            val d0 = key[at].toInt() and 0xFF
            val d1 = key[at + 1].toInt() and 0xFF
            val value = data[index].toInt() and 0xFF
            var mixed = ((((value shl 4) or (value ushr 4)) and 0xFF) + d0) and 0xFF
            mixed = mixed.inv() xor d1
            val masked = mixed and 0xFF
            mixed = ((((masked shl 3) or (masked ushr 5)) and 0xFF) + d1) and 0xFF
            mixed = (mixed xor d0) and 0xFF
            encoded[length - index - 1] = mixed.inv().toByte()
        }
        val last = (encoded[length - 1].toInt() xor encoded[length - 2].toInt()) and 0xFF
        val first = encoded[0].toInt() and 0xFF
        encoded[0] = (last.inv() + first).toByte()
        encoded[1] = ((encoded[0].toInt() xor encoded[length - 1].toInt() xor 0xFE) + (encoded[1].toInt() and 0xFF)).toByte()
        encoded[2] = ((encoded[2].toInt() and 0xFF) + ((last - first) xor rotl8(encoded[1].toInt() and 0xFF, 3) xor 2)).toByte()
        for (index in 0 until length - 4) {
            val temp = rotl8(encoded[index + 2].toInt() and 0xFF, 3) xor
                (encoded[index + 1].toInt() and 0xFF) xor ((index + 3) and 0xFF)
            encoded[index + 3] = (temp.inv() + (encoded[index + 3].toInt() and 0xFF)).toByte()
        }
        encoded[length - 1] = (encoded[length - 1].toInt() xor encoded[length - 2].toInt()).toByte()
        var total = 0
        for (index in 1 until length) total = (total + (encoded[index].toInt() and 0xFF)) and 0xFF
        encoded[0] = ((encoded[0].toInt() xor encoded[1].toInt()) + total).toByte()
        return encoded
    }

    private fun rotl8(value: Int, shift: Int): Int =
        (((value shl shift) or (value ushr (8 - shift))) and 0xFF)
}
