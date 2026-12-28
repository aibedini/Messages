package com.autonomousone.messages.companion.ui

/** A QR symbol without its quiet zone; [get] is true for a dark module. */
class QrCode(val size: Int, private val modules: BooleanArray) {
    operator fun get(x: Int, y: Int): Boolean = modules[y * size + x]
}

/**
 * A QR encoder for the short pairing text: alphanumeric mode, error level M, versions 1 to 3
 * (61 characters), which are the ones with a single error correction block.
 */
object QrEncoder {
    private const val ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ $%*+-./:"
    private val DATA_WORDS = intArrayOf(16, 28, 44)
    private val EC_WORDS = intArrayOf(10, 16, 26)

    /** @param mask one of the eight mask patterns; null picks the most readable. */
    fun encode(text: String, mask: Int? = null): QrCode {
        require(text.all { it in ALPHABET }) { "Not alphanumeric" }
        val bits = 4 + 9 + text.length / 2 * 11 + text.length % 2 * 6
        val version = DATA_WORDS.indexOfFirst { bits <= it * 8 } + 1
        require(version > 0) { "Too long" }
        val data = dataWords(text, DATA_WORDS[version - 1])
        val symbol = Symbol(version)
        symbol.place(data + errorCorrection(data, EC_WORDS[version - 1]))
        return if (mask != null) {
            symbol.masked(mask)
        } else {
            (0..7).map(symbol::masked).minBy(::penalty)
        }
    }

    private fun dataWords(text: String, capacity: Int): IntArray {
        val bits = ArrayList<Boolean>(capacity * 8)
        fun put(value: Int, length: Int) {
            for (i in length - 1 downTo 0) bits.add((value shr i) and 1 == 1)
        }
        put(0b0010, 4)
        put(text.length, 9)
        for (pair in text.chunked(2)) {
            if (pair.length == 2) put(ALPHABET.indexOf(pair[0]) * 45 + ALPHABET.indexOf(pair[1]), 11)
            else put(ALPHABET.indexOf(pair[0]), 6)
        }
        put(0, minOf(4, capacity * 8 - bits.size))
        while (bits.size % 8 != 0) bits.add(false)
        val words = IntArray(capacity)
        val used = bits.size / 8
        for (i in 0 until used) words[i] = (0..7).fold(0) { w, b -> (w shl 1) or (if (bits[i * 8 + b]) 1 else 0) }
        for (i in used until capacity) words[i] = if ((i - used) % 2 == 0) 0xEC else 0x11
        return words
    }

    /** Multiplication in GF(256) with the QR polynomial. */
    private fun times(a: Int, b: Int): Int {
        var product = 0
        for (i in 7 downTo 0) {
            product = (product shl 1) xor ((product shr 7) * 0x11D)
            product = product xor (((b shr i) and 1) * a)
        }
        return product
    }

    /** Reed-Solomon remainder of [data] for [count] check words. */
    private fun errorCorrection(data: IntArray, count: Int): IntArray {
        // The generator's coefficients, highest degree first, without the leading 1.
        val divisor = IntArray(count).also { it[count - 1] = 1 }
        var root = 1
        repeat(count) {
            for (j in 0 until count) {
                divisor[j] = times(divisor[j], root)
                if (j + 1 < count) divisor[j] = divisor[j] xor divisor[j + 1]
            }
            root = times(root, 2)
        }
        val rest = IntArray(count)
        for (word in data) {
            val factor = word xor rest[0]
            rest.copyInto(rest, 0, 1, count)
            rest[count - 1] = 0
            for (i in 0 until count) rest[i] = rest[i] xor times(divisor[i], factor)
        }
        return rest
    }

    private class Symbol(version: Int) {
        val size = 17 + 4 * version
        private val modules = BooleanArray(size * size)
        /** Modules that are part of the pattern, which data and masks leave alone. */
        private val fixed = BooleanArray(size * size)

        init {
            for (i in 0 until size) {
                set(6, i, i % 2 == 0)
                set(i, 6, i % 2 == 0)
            }
            // Finders with their light separators, then the one alignment pattern of versions 2 and 3.
            for ((cx, cy) in listOf(3 to 3, size - 4 to 3, 3 to size - 4)) square(cx, cy, 4) { it != 2 && it != 4 }
            if (version > 1) square(size - 7, size - 7, 2) { it != 1 }
            format(0)
        }

        private fun set(x: Int, y: Int, dark: Boolean) {
            modules[y * size + x] = dark
            fixed[y * size + x] = true
        }

        private fun square(cx: Int, cy: Int, radius: Int, dark: (ring: Int) -> Boolean) {
            for (dy in -radius..radius) for (dx in -radius..radius) {
                val x = cx + dx
                val y = cy + dy
                if (x in 0 until size && y in 0 until size) set(x, y, dark(maxOf(Math.abs(dx), Math.abs(dy))))
            }
        }

        private fun format(mask: Int) {
            // Error level M is 00, so the data is the mask number; BCH(15,5) protects it.
            var rest = mask
            repeat(10) { rest = (rest shl 1) xor ((rest shr 9) * 0x537) }
            val bits = ((mask shl 10) or rest) xor 0x5412
            fun bit(i: Int) = (bits shr i) and 1 == 1
            for (i in 0..5) set(8, i, bit(i))
            set(8, 7, bit(6))
            set(8, 8, bit(7))
            set(7, 8, bit(8))
            for (i in 9..14) set(14 - i, 8, bit(i))
            for (i in 0..7) set(size - 1 - i, 8, bit(i))
            for (i in 8..14) set(8, size - 15 + i, bit(i))
            set(8, size - 8, true)
        }

        /** Two columns at a time from the right, alternating up and down. */
        fun place(words: IntArray) {
            var i = 0
            var right = size - 1
            while (right >= 1) {
                if (right == 6) right = 5
                for (step in 0 until size) {
                    val y = if ((right + 1) and 2 == 0) size - 1 - step else step
                    for (x in intArrayOf(right, right - 1)) {
                        if (fixed[y * size + x] || i >= words.size * 8) continue
                        modules[y * size + x] = (words[i / 8] shr (7 - i % 8)) and 1 == 1
                        i++
                    }
                }
                right -= 2
            }
        }

        fun masked(mask: Int): QrCode {
            format(mask)
            val out = modules.copyOf()
            for (y in 0 until size) for (x in 0 until size) {
                val flip = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> (x / 3 + y / 2) % 2 == 0
                    5 -> x * y % 2 + x * y % 3 == 0
                    6 -> (x * y % 2 + x * y % 3) % 2 == 0
                    7 -> ((x + y) % 2 + x * y % 3) % 2 == 0
                    else -> throw IllegalArgumentException("No mask $mask")
                }
                if (flip && !fixed[y * size + x]) out[y * size + x] = !out[y * size + x]
            }
            return QrCode(size, out)
        }
    }

    /** The standard's four readability penalties; lower is better. */
    private fun penalty(code: QrCode): Int {
        val size = code.size
        var score = 0
        var dark = 0
        val finderLike = listOf("10111010000", "00001011101")
        for (i in 0 until size) {
            val row = String(CharArray(size) { if (code[it, i]) '1' else '0' })
            val column = String(CharArray(size) { if (code[i, it]) '1' else '0' })
            for (line in listOf(row, column)) {
                var run = 1
                for (j in 1..size) {
                    if (j < size && line[j] == line[j - 1]) {
                        run++
                    } else {
                        if (run >= 5) score += run - 2
                        run = 1
                    }
                }
                for (pattern in finderLike) {
                    score += 40 * (0..size - pattern.length).count { line.startsWith(pattern, it) }
                }
            }
            dark += row.count { it == '1' }
        }
        for (y in 0 until size - 1) for (x in 0 until size - 1) {
            val c = code[x, y]
            if (code[x + 1, y] == c && code[x, y + 1] == c && code[x + 1, y + 1] == c) score += 3
        }
        score += Math.abs(dark * 20 - size * size * 10) / (size * size) * 10
        return score
    }
}
