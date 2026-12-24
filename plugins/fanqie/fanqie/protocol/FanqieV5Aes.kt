package com.dsh.vbz.plugin.fanqie.protocol

/** V5 的 AES 变体与 x-helios。 */
internal class AesV5(key: ByteArray, ts: Int) {
    private val sbox: IntArray
    private val con: IntArray
    private val order: IntArray
    private val keys: Array<IntArray>

    init {
        val initialBase = intArrayOf(0xbbb5_de72.toInt(), 0xd463_8d5b.toInt(), 0x92a5_f73b.toInt(), 0x89f8_a1c9.toInt())
        val conBase = arrayOf(
            intArrayOf(2, 0, 3, 1),
            intArrayOf(1, 3, 2, 0),
            intArrayOf(3, 2, 1, 0),
            intArrayOf(2, 3, 1, 0)
        )
        val orderBase = arrayOf(
            intArrayOf(0, 9, 14, 15, 4, 13, 2, 7, 8, 1, 6, 3, 12, 5, 10, 11),
            intArrayOf(0, 9, 14, 11, 4, 13, 2, 3, 8, 1, 6, 15, 12, 5, 10, 7),
            intArrayOf(0, 9, 14, 3, 4, 13, 2, 15, 8, 1, 6, 11, 12, 5, 10, 7),
            intArrayOf(0, 9, 14, 15, 4, 13, 2, 3, 8, 1, 6, 11, 12, 5, 10, 7)
        )
        val word = ts and 3
        val initial = initialBase[word]
        sbox = IntArray(256) { FanqieV5Tables.sbox[word * 256 + it].toInt() and 0xFF }
        con = conBase[word].copyOf()
        order = orderBase[word].copyOf()

        val expanded = IntArray(48)
        val initialBytes = FanqieV5Primitives.le32(initial)
        for (offset in 0 until 4) {
            for (j in 0 until 4) expanded[offset * 4 + j] = initialBytes[j].toInt() and 0xFF
        }
        for (index in 0 until 16) expanded[index] = expanded[index] xor (key[index].toInt() and 0xFF)
        var rotation = 8
        for (index in 4 until 12) {
            val at = 4 * (index - 1)
            var a = expanded[at]
            var b = expanded[at + 1]
            var c = expanded[at + 2]
            var d = expanded[at + 3]
            if (index and 3 == 0) {
                val mixed = ((initial ushr (rotation and 24)) xor sbox[b]) and 0xFF
                val oldB = sbox[c]
                val oldC = sbox[d]
                val oldD = sbox[a]
                a = mixed
                b = oldB
                c = oldC
                d = oldD
            }
            rotation += 2
            expanded[at + 4] = a xor expanded[at - 12]
            expanded[at + 5] = b xor expanded[at - 11]
            expanded[at + 6] = c xor expanded[at - 10]
            expanded[at + 7] = d xor expanded[at - 9]
        }
        keys = Array(12) { index ->
            IntArray(4) { j -> expanded[index * 4 + j] }
        }
    }

    private fun addCon(rows: Array<IntArray>, start: Int) {
        for (row in 0 until 4) {
            for (column in 0 until 4) {
                rows[row][column] = rows[row][column] xor keys[start + row][con[column]]
            }
        }
    }

    fun block(value: ByteArray): ByteArray {
        val rows = Array(4) { row -> IntArray(4) { col -> value[row * 4 + col].toInt() and 0xFF } }
        addCon(rows, 0)
        for (round in 1..2) {
            for (row in 0 until 4) for (column in 0 until 4) rows[row][column] = sbox[rows[row][column]]
            val previous = Array(4) { rows[it].copyOf() }
            for (row in 0 until 4) rows[row] = previous[con[row]].copyOf()
            val flat = IntArray(16)
            for (row in 0 until 4) for (col in 0 until 4) flat[row * 4 + col] = rows[row][col]
            for (index in 0 until 16) rows[index / 4][index % 4] = flat[order[index]]
            if (round == 1) {
                for (row in 0 until 4) {
                    val prev = rows[row].copyOf()
                    for (column in 0 until 4) rows[row][column] = prev[con[column]]
                }
                for (column in 0 until 4) {
                    val sum = rows[0][column] xor rows[1][column] xor rows[2][column] xor rows[3][column]
                    val first = rows[0][column]
                    rows[0][column] = rows[0][column] xor sum xor dbl(rows[0][column] xor rows[1][column])
                    rows[1][column] = rows[1][column] xor sum xor dbl(rows[1][column] xor rows[2][column])
                    rows[2][column] = rows[2][column] xor sum xor dbl(rows[2][column] xor rows[3][column])
                    rows[3][column] = rows[3][column] xor sum xor dbl(rows[3][column] xor first)
                }
            }
            addCon(rows, round * 4)
        }
        for (row in 0 until 4) for (column in 0 until 4) {
            rows[row][column] = rows[row][column] xor keys[4 + row][column]
        }
        val output = ByteArray(16)
        for (row in 0 until 4) for (column in 0 until 4) {
            output[row * 4 + column] = rows[row][column].toByte()
        }
        return output
    }

    private fun dbl(value: Int): Int = ((value shl 1) xor (if (value and 0x80 != 0) 0x1b else 0)) and 0xFF

    fun encrypt(source: ByteArray, iv: ByteArray): ByteArray {
        require(source.size >= 248) { "V5 AES payload is shorter than 248 bytes" }
        val wire = intArrayOf(6, 5, 3, 4, 2, 7, 1, 0)
        val compact = intArrayOf(1, 7, 3, 6, 2, 0, 4, 5)
        val plain = IntArray(32)
        for (index in 0 until 31) {
            for (position in 0 until 8) {
                val bit = ((source[index * 8 + position].toInt() and 0xFF) ushr wire[position]) and 1
                plain[index] = plain[index] or (bit shl compact[position])
            }
        }
        plain[31] = 1
        val head = ByteArray(16) { (plain[it] xor (iv[it].toInt() and 0xFF)).toByte() }
        val first = block(head)
        val tail = ByteArray(16) { (plain[16 + it] xor (first[it].toInt() and 0xFF)).toByte() }
        val second = block(tail)
        val bits = first + second
        val output = source.copyOf()
        for (index in 0 until 31) {
            for (position in 0 until 8) {
                val at = index * 8 + position
                val bit = ((bits[index].toInt() and 0xFF) ushr compact[position]) and 1
                val cleared = (output[at].toInt() and 0xFF) and (1 shl wire[position]).inv()
                output[at] = (cleared or (bit shl wire[position])).toByte()
            }
        }
        return byteArrayOf(bits[31]) + output
    }
}

internal fun fanqieHelios(ts: Int, random: Int): String =
    FanqieArgusSigner.ladonEncrypt(
        ts.toLong() and 0xFFFF_FFFFL,
        FanqieV5Primitives.LICENSE,
        FanqieV5Primitives.APP_ID,
        FanqieV5Primitives.le32(random)
    )
