package dev.termish.term

/** 终端内联图片原始数据（已解码的编码图片字节，如 PNG/JPEG/GIF/WebP）。 */
class TerminalImageData(
    val id: Long,
    val bytes: ByteArray,
    val kittyId: Int? = null,
)

/** 终端内联图片在缓冲区中的锚定位置（绝对行号与单元格宽高）。 */
data class TerminalImagePlacement(
    val imageId: Long,
    val absRow: Int,
    val col: Int,
    val cols: Int,
    val rows: Int,
)

/**
 * 终端内联图片存储与有界 LRU 缓存。
 * 限制单图体积与总字节数，防止远端高频输出大图导致 OOM。
 */
class TerminalImageStore(
    val maxSingleBytes: Int = 8 * 1024 * 1024,
    val maxTotalBytes: Int = 32 * 1024 * 1024,
    val maxImages: Int = 24,
) {
    private var nextId: Long = 1L
    private val images = LinkedHashMap<Long, TerminalImageData>()
    private val kittyIdIndex = HashMap<Int, Long>()
    private val placements = ArrayList<TerminalImagePlacement>()
    private var totalBytes: Int = 0

    var version: Long = 0L
        private set

    fun imageCount(): Int = images.size

    fun placementCount(): Int = placements.size

    fun totalCachedBytes(): Int = totalBytes

    fun getImage(id: Long): TerminalImageData? = images[id]

    /** 存入图片数据；若超出单图上限或为空返回 null。 */
    fun storeImage(
        bytes: ByteArray,
        kittyId: Int? = null,
    ): Long? {
        if (bytes.isEmpty() || bytes.size > maxSingleBytes) return null
        if (kittyId != null) {
            kittyIdIndex[kittyId]?.let { removeImage(it) }
        }
        evictIfNeeded(bytes.size)
        val id = nextId++
        images[id] = TerminalImageData(id = id, bytes = bytes, kittyId = kittyId)
        if (kittyId != null) kittyIdIndex[kittyId] = id
        totalBytes += bytes.size
        version++
        return id
    }

    /** 在指定绝对行与列放置已存储的图片。 */
    fun addPlacement(
        imageId: Long,
        absRow: Int,
        col: Int,
        cols: Int,
        rows: Int,
    ): Boolean {
        if (imageId !in images) return false
        placements.add(
            TerminalImagePlacement(
                imageId = imageId,
                absRow = absRow,
                col = col.coerceAtLeast(0),
                cols = cols.coerceAtLeast(1),
                rows = rows.coerceAtLeast(1),
            ),
        )
        version++
        return true
    }

    /** 按 Kitty 图片 ID 放置已上传的图片。 */
    fun placeByKittyId(
        kittyId: Int,
        absRow: Int,
        col: Int,
        cols: Int,
        rows: Int,
    ): Boolean {
        val id = kittyIdIndex[kittyId] ?: return false
        return addPlacement(id, absRow, col, cols, rows)
    }

    /** 查询与视口 [startAbs, endAbs) 有交集的全部图片放置项。 */
    fun placementsInViewport(
        startAbs: Int,
        endAbs: Int,
    ): List<TerminalImagePlacement> {
        if (placements.isEmpty()) return emptyList()
        return placements.filter { p ->
            val pEnd = p.absRow + p.rows
            pEnd > startAbs && p.absRow < endAbs
        }
    }

    /** 查找覆盖指定绝对行与列的最新图片放置项（用于点击放大预览）。 */
    fun findPlacementAt(
        absRow: Int,
        col: Int,
    ): TerminalImagePlacement? {
        for (i in placements.lastIndex downTo 0) {
            val p = placements[i]
            if (absRow in p.absRow until (p.absRow + p.rows) && col in p.col until (p.col + p.cols)) {
                return p
            }
        }
        return null
    }

    fun deleteByKittyId(kittyId: Int) {
        val id = kittyIdIndex.remove(kittyId) ?: return
        removeImage(id)
    }

    fun clear() {
        if (images.isEmpty() && placements.isEmpty()) return
        images.clear()
        kittyIdIndex.clear()
        placements.clear()
        totalBytes = 0
        version++
    }

    private fun evictIfNeeded(incomingBytes: Int) {
        while (images.isNotEmpty() && (totalBytes + incomingBytes > maxTotalBytes || images.size >= maxImages)) {
            val oldestId = images.keys.first()
            removeImage(oldestId)
        }
    }

    private fun removeImage(id: Long) {
        val removed = images.remove(id) ?: return
        totalBytes = (totalBytes - removed.bytes.size).coerceAtLeast(0)
        removed.kittyId?.let { kid ->
            if (kittyIdIndex[kid] == id) kittyIdIndex.remove(kid)
        }
        placements.removeAll { it.imageId == id }
        version++
    }
}
