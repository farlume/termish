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
    // Remaining rows are a crop of the original image, never a rescaled thumbnail.
    val sourceRow: Int = 0,
    val sourceRows: Int = rows,
    val placementId: Int? = null,
    val source: ImageSourceRect = ImageSourceRect(),
)

/** Kitty pixel crop, independent of the cell rows clipped by local history. */
data class ImageSourceRect(
    val x: Int = 0,
    val y: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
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
        placementId: Int? = null,
        sourceRow: Int = 0,
        source: ImageSourceRect = ImageSourceRect(),
    ): Boolean {
        if (imageId !in images) return false
        if (placementId != null && placementId != 0) {
            placements.removeAll { it.imageId == imageId && it.placementId == placementId }
        }
        if (sourceRow >= rows) return true
        placements.add(
            TerminalImagePlacement(
                imageId = imageId,
                absRow = absRow,
                col = col.coerceAtLeast(0),
                cols = cols.coerceAtLeast(1),
                rows = (rows - sourceRow).coerceAtLeast(1),
                sourceRow = sourceRow,
                sourceRows = rows.coerceAtLeast(1),
                placementId = placementId,
                source = source,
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

    internal fun kittyImageId(kittyId: Int): Long? = kittyIdIndex[kittyId]

    /** Scroll only rows in [start, end). Split at margins so fixed headers stay fixed. */
    internal fun moveRows(
        start: Int,
        end: Int,
        delta: Int,
    ) {
        if (placements.isEmpty() || end <= start || delta == 0) return
        val result = ArrayList<TerminalImagePlacement>(placements.size)
        for (p in placements) {
            val bottom = p.absRow + p.rows
            if (bottom <= start || p.absRow >= end) {
                result.add(p)
                continue
            }

            fun retain(
                first: Int,
                last: Int,
                shift: Int,
            ) {
                if (last <= first) return
                result.add(
                    p.copy(
                        absRow = first + shift,
                        rows = last - first,
                        sourceRow = p.sourceRow + (first - p.absRow),
                    ),
                )
            }
            retain(p.absRow, start, 0)
            retain(maxOf(p.absRow, start, start - delta), minOf(bottom, end, end - delta), delta)
            retain(end, bottom, 0)
        }
        if (placements == result) return
        val affected = placements.mapTo(mutableSetOf()) { it.imageId }
        placements.clear()
        placements.addAll(result)
        releaseUnplaced(affected)
        version++
    }

    /** ED2 erases the visible grid only. Kitty uploads may be placed again by ID. */
    internal fun eraseVisible(
        start: Int,
        end: Int,
    ) {
        moveRows(start, end, end - start)
    }

    internal fun removeKittyPlacements(
        start: Int,
        id: Int?,
        placement: Int?,
        free: Boolean,
    ) {
        val affected = mutableSetOf<Long>()
        val removed =
            placements.removeAll { p ->
                val kittyId = images[p.imageId]?.kittyId
                val match =
                    (if (id == null) p.absRow + p.rows > start else id == kittyId) &&
                        (placement == null || placement == p.placementId)
                if (match) affected.add(p.imageId)
                match
            }
        if (free) {
            if (id != null && placement == null) kittyIdIndex[id]?.let { affected.add(it) }
            for (image in affected) {
                if (placements.none { it.imageId == image }) removeImage(image)
            }
        }
        if (removed) {
            releaseUnplaced(affected)
            version++
        }
    }

    private fun releaseUnplaced(affected: Set<Long>) {
        // Anonymous data cannot be re-placed. Keep named uploads within the usual cache budget.
        val unused =
            images.values.filter { data ->
                data.id in affected && data.kittyId == null && placements.none { it.imageId == data.id }
            }
        for (data in unused) removeImage(data.id)
    }

    /** Image bytes are immutable. Snapshot placements separately for independent scrollback. */
    internal fun copyFrom(
        other: TerminalImageStore,
        offset: Int = 0,
    ): Boolean {
        if (other === this || (other.images.isEmpty() && images.isEmpty())) return false
        val mapped =
            if (offset == 0) {
                other.placements
            } else {
                other.placements.mapNotNull { p ->
                    val cut = (offset - p.absRow).coerceAtLeast(0)
                    if (cut >= p.rows) {
                        null
                    } else {
                        p.copy(
                            absRow = p.absRow + cut - offset,
                            sourceRow = p.sourceRow + cut,
                            rows = p.rows - cut,
                        )
                    }
                }
            }
        if (placements == mapped && images == other.images && nextId == other.nextId) return false
        images.clear()
        images.putAll(other.images)
        placements.clear()
        placements.addAll(mapped)
        kittyIdIndex.clear()
        kittyIdIndex.putAll(other.kittyIdIndex)
        totalBytes = other.totalBytes
        nextId = other.nextId
        version++
        return true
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
