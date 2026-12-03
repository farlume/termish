package dev.termish.term

/**
 * 纯 Kotlin 无压缩 PNG 编码器：将 Kitty Graphics 协议的原始 RGB（f=24）/ RGBA（f=32）
 * 像素字节封装为标准 PNG，以便复用跨平台 `decodeImage()`（Android Bitmap / iOS Skia）。
 */
internal object RawPngEncoder {
    private const val MAX_DIM = 4096

    fun encode(
        raw: ByteArray,
        width: Int,
        height: Int,
        hasAlpha: Boolean,
    ): ByteArray? {
        if (width !in 1..MAX_DIM || height !in 1..MAX_DIM) return null
        val bpp = if (hasAlpha) 4 else 3
        val expected = width.toLong() * height.toLong() * bpp.toLong()
        if (expected > Int.MAX_VALUE || raw.size < expected.toInt()) return null

        val rowBytes = width * bpp
        val scanlines = ByteArray(height * (rowBytes + 1))
        for (y in 0 until height) {
            val dst = y * (rowBytes + 1)
            scanlines[dst] = 0 // filter type 0 (None)
            raw.copyInto(scanlines, dst + 1, y * rowBytes, (y + 1) * rowBytes)
        }

        val zlib = deflateStored(scanlines)
        val ihdr = ByteArray(13)
        putIntBE(ihdr, 0, width)
        putIntBE(ihdr, 4, height)
        ihdr[8] = 8 // bit depth
        ihdr[9] = if (hasAlpha) 6 else 2 // RGBA or RGB
        ihdr[10] = 0 // compression
        ihdr[11] = 0 // filter
        ihdr[12] = 0 // interlace

        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val cIhdr = pngChunk("IHDR", ihdr)
        val cIdat = pngChunk("IDAT", zlib)
        val cIend = pngChunk("IEND", ByteArray(0))

        val out = ByteArray(sig.size + cIhdr.size + cIdat.size + cIend.size)
        var off = 0
        sig.copyInto(out, off)
        off += sig.size
        cIhdr.copyInto(out, off)
        off += cIhdr.size
        cIdat.copyInto(out, off)
        off += cIdat.size
        cIend.copyInto(out, off)
        return out
    }

    private fun deflateStored(data: ByteArray): ByteArray {
        val maxBlock = 65535
        val blockCount = ((data.size + maxBlock - 1) / maxBlock).coerceAtLeast(1)
        val out = ByteArray(2 + data.size + blockCount * 5 + 4)
        out[0] = 0x78 // CMF: deflate, 32K window
        out[1] = 0x01 // FLG: no dict, check bits
        var off = 2
        var pos = 0
        while (pos < data.size || (data.isEmpty() && pos == 0)) {
            val len = minOf(maxBlock, data.size - pos)
            val isFinal = pos + len >= data.size
            out[off++] = if (isFinal) 1 else 0
            out[off++] = (len and 0xFF).toByte()
            out[off++] = ((len ushr 8) and 0xFF).toByte()
            val nlen = len xor 0xFFFF
            out[off++] = (nlen and 0xFF).toByte()
            out[off++] = ((nlen ushr 8) and 0xFF).toByte()
            if (len > 0) {
                data.copyInto(out, off, pos, pos + len)
                off += len
            }
            pos += len
            if (data.isEmpty()) break
        }
        putIntBE(out, off, adler32(data))
        return out
    }

    private fun pngChunk(
        type: String,
        data: ByteArray,
    ): ByteArray {
        val out = ByteArray(12 + data.size)
        putIntBE(out, 0, data.size)
        for (i in 0 until 4) out[4 + i] = type[i].code.toByte()
        data.copyInto(out, 8)
        putIntBE(out, 8 + data.size, crc32(out, 4, 4 + data.size))
        return out
    }

    private fun putIntBE(
        buf: ByteArray,
        offset: Int,
        value: Int,
    ) {
        buf[offset] = ((value ushr 24) and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 3] = (value and 0xFF).toByte()
    }

    private fun adler32(data: ByteArray): Int {
        var s1 = 1
        var s2 = 0
        for (b in data) {
            s1 = (s1 + (b.toInt() and 0xFF)) % 65521
            s2 = (s2 + s1) % 65521
        }
        return (s2 shl 16) or s1
    }

    private val crcTable: IntArray =
        IntArray(256) { n ->
            var c = n
            repeat(8) {
                c = if ((c and 1) != 0) (0xEDB88320.toInt() xor (c ushr 1)) else (c ushr 1)
            }
            c
        }

    private fun crc32(
        buf: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        var c = -1
        for (i in offset until offset + length) {
            c = crcTable[(c xor (buf[i].toInt() and 0xFF)) and 0xFF] xor (c ushr 8)
        }
        return c xor -1
    }
}
