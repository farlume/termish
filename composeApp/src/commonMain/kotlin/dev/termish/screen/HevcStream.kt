package dev.termish.screen

/**
 * HEVC (H.265) Annex-B 码流解析工具：用于自动识别 H.265 帧、提取 VPS/SPS/PPS 并判定关键帧。
 */
object HevcStream {
    private const val NAL_IDR_W_RADL = 19
    private const val NAL_IDR_N_LP = 20
    private const val NAL_CRA_NUT = 21
    private const val NAL_VPS = 32
    private const val NAL_SPS = 33
    private const val NAL_PPS = 34

    data class ParameterSets(
        val vps: ByteArray? = null,
        val sps: ByteArray? = null,
        val pps: ByteArray? = null,
    ) {
        val ready: Boolean get() = vps != null && sps != null && pps != null

        fun toCsd0(): ByteArray {
            val a = vps ?: ByteArray(0)
            val b = sps ?: ByteArray(0)
            val c = pps ?: ByteArray(0)
            val out = ByteArray(a.size + b.size + c.size)
            a.copyInto(out, 0)
            b.copyInto(out, a.size)
            c.copyInto(out, a.size + b.size)
            return out
        }
    }

    /** 判定当前 Annex-B 帧是否包含 HEVC VPS/SPS/PPS（用于自动切换 video/hevc 解码器）。 */
    fun looksLikeHevc(frame: ByteArray): Boolean {
        val ps = extractParameterSets(frame)
        return ps.vps != null && ps.sps != null
    }

    /** 判定当前 HEVC 帧是否包含随机访问关键帧（IDR / CRA）。 */
    fun containsIdr(frame: ByteArray): Boolean {
        var found = false
        forEachNal(frame) { start, _, headerPos ->
            if (headerPos < frame.size) {
                val nalType = (frame[headerPos].toInt() shr 1) and 0x3F
                if (nalType == NAL_IDR_W_RADL || nalType == NAL_IDR_N_LP || nalType == NAL_CRA_NUT) {
                    found = true
                }
            }
            @Suppress("UNUSED_EXPRESSION")
            start
        }
        return found
    }

    /** 提取带起始码的 VPS / SPS / PPS。 */
    fun extractParameterSets(frame: ByteArray): ParameterSets {
        var vps: ByteArray? = null
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        forEachNal(frame) { start, end, headerPos ->
            if (headerPos < frame.size) {
                when ((frame[headerPos].toInt() shr 1) and 0x3F) {
                    NAL_VPS -> vps = frame.copyOfRange(start, end)
                    NAL_SPS -> sps = frame.copyOfRange(start, end)
                    NAL_PPS -> pps = frame.copyOfRange(start, end)
                }
            }
        }
        return ParameterSets(vps = vps, sps = sps, pps = pps)
    }

    private inline fun forEachNal(
        data: ByteArray,
        block: (start: Int, end: Int, headerPos: Int) -> Unit,
    ) {
        val n = data.size
        var i = 0
        var nalStart = -1
        var headerPos = -1
        while (i < n - 3) {
            val scLen =
                when {
                    data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte() -> 3
                    i < n - 4 &&
                        data[i] == 0.toByte() &&
                        data[i + 1] == 0.toByte() &&
                        data[i + 2] == 0.toByte() &&
                        data[i + 3] == 1.toByte() -> 4
                    else -> 0
                }
            if (scLen > 0) {
                if (nalStart >= 0) {
                    block(nalStart, i, headerPos)
                }
                nalStart = i
                headerPos = i + scLen
                i += scLen
            } else {
                i++
            }
        }
        if (nalStart >= 0) {
            block(nalStart, n, headerPos)
        }
    }
}
