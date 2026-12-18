package dev.termish.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.termish.term.CellAttr
import dev.termish.term.DEFAULT_BG
import dev.termish.term.DEFAULT_CURSOR
import dev.termish.term.DEFAULT_FG
import dev.termish.term.TerminalBuffer
import dev.termish.term.TerminalCell
import dev.termish.term.TerminalImageData
import dev.termish.term.TerminalLine
import dev.termish.term.TerminalLinkDetector
import dev.termish.term.TerminalPalette
import dev.termish.term.TerminalSearch
import dev.termish.term.TerminalSearchMatch
import dev.termish.term.TerminalTapTarget
import dev.termish.ui.theme.Sizes
import dev.termish.ui.theme.TerminalTheme
import dev.termish.util.LocalTerminalFont
import dev.termish.util.cjkFontFamily
import dev.termish.util.decodeImage
import dev.termish.util.monospaceFontFamily
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

// 基础 16 色值 → ANSI 索引的预计算映射（替代每帧线性 indexOf）
private val BASIC_16_INDEX: Map<Int, Int> =
    TerminalPalette.BASIC_16.mapIndexed { i, v -> v to i }.toMap()

private fun cellColor(
    c: Int,
    theme: TerminalTheme,
): Color {
    val idx = BASIC_16_INDEX[c]
    return if (idx != null) theme.ansi(idx) else Color(0xFF000000.toInt() or c)
}

/** 按背景亮度取黑/白前景，保证「远端只设底色、留默认前景」时叠加场景可读。 */
private fun contrastTextColor(bg: Color): Color {
    val l = bg.red * 0.299f + bg.green * 0.587f + bg.blue * 0.114f
    return if (l >= 0.5f) Color.Black else Color.White
}

private fun cellColors(
    cell: TerminalCell,
    theme: TerminalTheme,
): Pair<Color, Color> {
    // xterm 惯例：BOLD + 基本 8 色 → 提亮到 8-15
    val fgIdx = if (cell.attrs and CellAttr.BOLD != 0 && cell.fg in 0..7) cell.fg + 8 else cell.fg
    val bg = if (cell.bg == DEFAULT_BG) theme.background() else cellColor(cell.bg, theme)
    val fg =
        when {
            cell.fg != DEFAULT_FG -> cellColor(fgIdx, theme)
            // 远端只设了底色（代码块/高亮区），默认前景按底色亮度自动取黑/白，
            // 避免浅色主题下深底+深字渲染成黑色块
            cell.bg != DEFAULT_BG -> contrastTextColor(bg)
            else -> theme.foreground()
        }
    return if (cell.attrs and CellAttr.INVERSE != 0) Pair(bg, fg) else Pair(fg, bg)
}

private fun runFontWeight(attrs: Int): FontWeight? = if (attrs and CellAttr.BOLD != 0) FontWeight.Bold else null

/**
 * 跨平台追加 Unicode 码点。使用项目专属名称，避免 JVM StringBuilder 的同名成员
 * 遮蔽扩展、造成 JVM 与 Kotlin/Native 解析到不同实现。
 */
private fun StringBuilder.appendUnicodeCodePoint(cp: Int) {
    if (cp <= 0xFFFF) {
        append(cp.toChar())
    } else {
        val x = cp - 0x10000
        append((0xD800 + (x shr 10)).toChar())
        append((0xDC00 + (x and 0x3FF)).toChar())
    }
}

/**
 * 码点 → String。不能依赖 JVM 专有的 StringBuilder.appendCodePoint(cp)：
 * Kotlin/Native 的 StringBuilder 没有公开的 appendCodePoint 成员（stdlib 里仅有
 * internal 实现），会解析到本文件返回 Unit 的私有扩展 → Unit.toString()，
 * iOS 上每个宽字符都渲染成字面串 "kotlin.Unit"（中文乱码根因）；JVM 则因
 * java.lang.StringBuilder 成员遮蔽私有扩展而恰好正确——平台语义分叉，禁用。
 */
private fun codePointToString(cp: Int): String =
    when {
        cp <= 0xFFFF -> cp.toChar().toString()
        else -> {
            val x = cp - 0x10000
            val hi = 0xD800 + (x shr 10)
            val lo = 0xDC00 + (x and 0x3FF)
            "${hi.toChar()}${lo.toChar()}"
        }
    }

/** 一行内一个测量好的文本 run：x 为行内像素偏移，y 由绘制时行位置决定。 */
private class CachedTextRun(
    val layout: androidx.compose.ui.text.TextLayoutResult,
    val x: Float,
)

private class LineText(
    val runs: List<CachedTextRun>,
)

/** 按 (行 identity, version) 缓存测量好的文本 run：行内容不变（identity 同、
 *  version 未 bump）时重绘/滚动平移只回放布局，跳过文本测量——全屏文本布局是
 *  每帧最昂贵的部分。只有可见行会被绘制，LRU 容量取可见屏数倍即可。
 *  整体失效由外层 remember(style, wideStyle, theme) 负责（字号/主题变化即重建）。 */
private class LineTextCache(
    private val capacity: Int = 512,
) {
    private class Entry(
        val version: Long,
        val text: LineText,
    )

    // LinkedHashMap 保持插入序：get/put 时重插到末尾实现 LRU
    // （Kotlin common 的 LinkedHashMap 没有 accessOrder/removeEldestEntry）
    private val map = LinkedHashMap<Any, Entry>()

    fun get(line: TerminalLine): LineText? {
        val e = map.remove(line.identity) ?: return null
        map[line.identity] = e // 重插到末尾（标记最近使用）
        return if (e.version == line.version) e.text else null
    }

    fun put(
        line: TerminalLine,
        text: LineText,
    ) {
        map.remove(line.identity)
        map[line.identity] = Entry(line.version, text)
        if (map.size > capacity) {
            val it = map.keys.iterator()
            if (it.hasNext()) {
                it.next()
                it.remove() // 逐出最久未用
            }
        }
    }
}

/** 宽字符字形缓存键：21 位 Unicode 码点 + 32 位 ARGB + 1 位粗体 = 54 位无碰撞 Long。 */
internal fun wideGlyphCacheKey(
    codePoint: Int,
    fgArgb: Int,
    bold: Boolean,
): Long =
    ((codePoint.toLong() and 0x1FFFFFL) shl 33) or
        ((fgArgb.toLong() and 0xFFFFFFFFL) shl 1) or
        (if (bold) 1L else 0L)

/** 宽字符（CJK/全角）单字形布局 LRU 缓存：备用屏滚屏原地重写整屏行时，
 *  行缓存必然失效；Pad 大屏单帧有数千汉字，逐字复用 TextLayoutResult 可避免主线程卡死。 */
private class WideGlyphCache(
    private val capacity: Int = 2048,
) {
    private val map = LinkedHashMap<Long, TextLayoutResult>()

    fun get(key: Long): TextLayoutResult? {
        val v = map.remove(key) ?: return null
        map[key] = v
        return v
    }

    fun put(
        key: Long,
        layout: TextLayoutResult,
    ) {
        map.remove(key)
        map[key] = layout
        if (map.size > capacity) {
            val it = map.keys.iterator()
            if (it.hasNext()) {
                it.next()
                it.remove()
            }
        }
    }
}

internal fun encodeMouseEvent(
    btn: Int,
    col: Int,
    row: Int,
    cols: Int,
    rows: Int,
    release: Boolean,
    mouseSgr: Boolean,
    mouseUrxvt: Boolean,
): ByteArray {
    val c = (col + 1).coerceIn(1, cols.coerceAtLeast(1))
    val r = (row + 1).coerceIn(1, rows.coerceAtLeast(1))
    return if (mouseUrxvt) {
        "\u001b[$btn;$c;$r${if (release) "m" else "M"}".encodeToByteArray()
    } else if (mouseSgr) {
        "\u001b[<$btn;$c;$r${if (release) "m" else "M"}".encodeToByteArray()
    } else {
        if (c > 223 || r > 223) return ByteArray(0)
        val b = if (release) 3 else btn
        byteArrayOf(
            0x1b,
            '['.code.toByte(),
            'M'.code.toByte(),
            (32 + b).toByte(),
            (32 + c).toByte(),
            (32 + r).toByte(),
        )
    }
}

internal fun encodeMouseWheelBatch(
    btn: Int,
    col: Int,
    row: Int,
    cols: Int,
    rows: Int,
    count: Int,
    mouseSgr: Boolean,
    mouseUrxvt: Boolean,
): ByteArray {
    if (count <= 0) return ByteArray(0)
    val single = encodeMouseEvent(btn, col, row, cols, rows, release = false, mouseSgr = mouseSgr, mouseUrxvt = mouseUrxvt)
    if (single.isEmpty() || count == 1) return single
    val out = ByteArray(single.size * count)
    for (k in 0 until count) {
        single.copyInto(out, destinationOffset = k * single.size)
    }
    return out
}

private fun currentStartAbs(
    buffer: TerminalBuffer,
    scrollOffset: Int,
): Int {
    val scrollback = buffer.scrollbackSize()
    val offset = scrollOffset.coerceIn(0, scrollback)
    return (buffer.totalLines() - buffer.rows - offset).coerceAtLeast(0)
}

/** OSC 8 链接可打开的协议白名单：只放开常规 Web/邮件，避免远端内容触发 file://、intent:// 等。 */
private fun isSafeLinkScheme(url: String): Boolean {
    val scheme = url.substringBefore(':', "").lowercase()
    return scheme in setOf("http", "https", "mailto")
}

@Composable
fun TerminalView(
    controller: TerminalController,
    theme: TerminalTheme,
    fontSizeSp: Float,
    targetCols: Int = 0,
    /** 键盘/工具栏覆盖画布底部的高度（px）：用于向上平移画布保证光标可见。 */
    coveredBottomPx: Float = 0f,
    /** 软键盘是否弹出：仅在键盘弹出时向上平移画布，避免工具栏常驻把顶部（如 herdr 的 switch 菜单）顶出屏幕。 */
    keyboardVisible: Boolean = false,
    /** 首次量到真实画布尺寸后回调（用于以真实行列建连，避免先以 80x24 起 PTY）。 */
    onReady: (cols: Int, rows: Int) -> Unit = { _, _ -> },
    /**
     * 画布尺寸是否已稳定（布局链上游的常驻元素已量到）：false 时不 resize、
     * 不上报 [onReady]——首帧中间尺寸（如工具栏未量到、bottom padding 未
     * 生效）会以错误行数起 PTY / resize，TUI（herdr）跟着整体重排跳动。
     */
    sizeStable: Boolean = true,
    onCopy: (String) -> Unit,
    /** 点击终端中的远端文件路径时回调。 */
    onOpenPath: (String) -> Unit = {},
    /** 点击终端内联图片时回调（传入原始图片字节，用于全屏放大/保存）。 */
    onOpenImage: (ByteArray) -> Unit = {},
    /** 终端搜索命中项列表与当前高亮索引。 */
    searchMatches: List<TerminalSearchMatch> = emptyList(),
    activeSearchMatchIndex: Int = -1,
    /** 搜索跳转目标绝对行号与触发序号。 */
    searchScrollRow: Int? = null,
    searchScrollSeq: Int = 0,
    modifier: Modifier = Modifier,
) {
    val textMeasurer = rememberTextMeasurer(cacheSize = 2048)
    val density = LocalDensity.current

    val scroll = remember(controller) { TerminalScroll() }
    val currentLargeWindow by rememberUpdatedState(isLargeTerminalWindow())
    val decodedImages = remember(controller) { mutableMapOf<TerminalImageData, ImageBitmap?>() }
    val currentOnCopy by rememberUpdatedState(onCopy)
    val haptic = LocalHapticFeedback.current
    val currentOnOpenPath by rememberUpdatedState(onOpenPath)
    val currentOnOpenImage by rememberUpdatedState(onOpenImage)
    LaunchedEffect(searchScrollSeq) {
        val targetRow = searchScrollRow
        if (searchScrollSeq > 0 && targetRow != null) {
            scroll.moveTo(
                TerminalSearch.scrollOffsetForRow(controller.buffer, targetRow).toFloat(),
                controller.buffer.scrollbackSize(),
            )
        }
    }
    // DECSET 1007 sends discrete arrow keys, independent of local scrollback.
    var keyScrollPx by remember(controller) { mutableFloatStateOf(0f) }
    // 首次量到有效画布尺寸后置位（用真实行列建连）
    var readySent by remember { mutableStateOf(false) }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    val wheelScope = rememberCoroutineScope()

    val terminalFont = LocalTerminalFont.current
    val fontFamily = monospaceFontFamily()
    val cjkFont = cjkFontFamily()
    // 目标列数模式：字形宽度与字号成线性关系，用 12sp 参考测量反算所需字号
    // 注意：不能用 fontFamily 做键——monospaceFontFamily() 每次组合都返回新实例，
    // 用它做键会导致这里和下面的 sample/缓存 每帧重算或失效。统一用 terminalFont 枚举做键。
    val effectiveFontSizeSp =
        remember(canvasSize.width, targetCols, fontSizeSp, terminalFont, density) {
            if (targetCols > 0 && canvasSize.width > 0) {
                val ref = textMeasurer.measure("0".repeat(16), TextStyle(fontFamily = fontFamily, fontSize = 12.sp))
                val refCellW = ref.size.width.toFloat() / 16f
                val desiredCellW = canvasSize.width.toFloat() / targetCols
                var font = (12f * desiredCellW / refCellW).coerceIn(4f, 32f)
                // 文字测量按整数像素取整，直接反算的 cellW 可能偏大导致实际列数比目标少 1
                // （屏幕右侧留一条空白）。逐次实测校正：列数不足就按比例调小字号并留余量。
                var guard = 0
                while (guard < 5) {
                    val sample =
                        textMeasurer.measure(
                            "0".repeat(16),
                            TextStyle(fontFamily = fontFamily, fontSize = font.sp),
                        )
                    val measuredCellW = sample.size.width.toFloat() / 16f
                    val cols = (canvasSize.width / measuredCellW).toInt().coerceAtLeast(1)
                    if (cols >= targetCols || font <= 4f) break
                    font = (font * (desiredCellW / measuredCellW) * 0.99f).coerceIn(4f, 32f)
                    guard++
                }
                font
            } else {
                fontSizeSp
            }
        }

    val fontSize = effectiveFontSizeSp.sp
    val style = remember(effectiveFontSizeSp, terminalFont) { TextStyle(fontFamily = fontFamily, fontSize = fontSize) }
    // JetBrains Mono 不含 CJK 字形：宽字符（中文/日韩/全角/emoji）改用 cjkFontFamily()
    // （iOS 显式加载 PingFang SC，其他平台走系统回退），避免缺字显示成豆腐块/乱码。
    // 格宽仍按 JetBrains Mono 度量，宽字符天然占 2 格。
    val wideStyle = remember(effectiveFontSizeSp, terminalFont) { style.copy(fontFamily = cjkFont) }
    // 用较长采样串测单格宽度：避免小字号下单字符宽度像素取整带来的累积误差
    val sample = remember(effectiveFontSizeSp, terminalFont, density) { textMeasurer.measure("0".repeat(16), style) }
    val cellW = (sample.size.width.toFloat() / 16f).coerceAtLeast(1f)
    val cellH = (sample.size.height.toFloat() * 1.2f).coerceAtLeast(1f)
    val textTop = (cellH - sample.size.height) / 2f
    // pointerInput(Unit) 闭包只在首次组合创建一次，直接捕获 cellW/cellH 会
    // 定格旧值：改字号/旋转/resize 后点击→格子的换算全部错位。
    // rememberUpdatedState 返回的 State 实例稳定，旧闭包读取到的仍是实时值。
    val currentCellW by rememberUpdatedState(cellW)
    val currentCellH by rememberUpdatedState(cellH)

    // 按 (ARGB, bold, 窄/宽字体) 缓存 TextStyle，避免每帧每个 run 都 style.copy
    val textStyleCache = remember(effectiveFontSizeSp, terminalFont) { HashMap<Long, TextStyle>() }

    fun cachedTextStyle(
        base: TextStyle,
        fg: Color,
        bold: Boolean,
    ): TextStyle {
        val key =
            ((fg.toArgb().toLong() and 0xffffffffL) shl 2) or
                (if (bold) 2L else 0L) or
                (if (base === wideStyle) 1L else 0L)
        return textStyleCache.getOrPut(key) {
            base.copy(color = fg, fontWeight = if (bold) FontWeight.Bold else null)
        }
    }

    val buffer = controller.buffer
    val latestCanvasSize by rememberUpdatedState(canvasSize)
    val uriHandler = LocalUriHandler.current

    // 行级文本渲染缓存：键 (identity, version) 已随 COW/增量拷贝保证「内容变则
    // version 变」；字号/字体/主题变化时 remember 重建整体失效。
    val lineTextCache = remember(effectiveFontSizeSp, terminalFont, theme, density) { LineTextCache() }
    val redrawnLines = remember(lineTextCache) { RedrawnLineCache<LineText>() }
    val wideGlyphCache = remember(effectiveFontSizeSp, terminalFont, density) { WideGlyphCache() }

    fun measureWideGlyph(
        codePoint: Int,
        fgColor: Color,
        bold: Boolean,
    ): TextLayoutResult {
        val key = wideGlyphCacheKey(codePoint, fgColor.toArgb(), bold)
        return wideGlyphCache.get(key)
            ?: textMeasurer
                .measure(
                    codePointToString(codePoint),
                    cachedTextStyle(wideStyle, fgColor, bold),
                ).also { wideGlyphCache.put(key, it) }
    }

    // 测量一行的全部文本 run：窄字符按 (fg, attrs) 连续成 run，宽字符逐字走字形缓存。
    // 与下方背景/下划线 pass 的遍历规则保持一致。
    fun measureLineText(line: TerminalLine): LineText {
        val runs = ArrayList<CachedTextRun>()
        val sb = StringBuilder()
        var i = 0
        while (i < buffer.cols) {
            val cell = line.cells[i]
            if (cell.isWideTail) {
                i++
                continue
            }
            if (cell.codePoint == ' '.code && cell.attrs and (CellAttr.UNDERLINE or CellAttr.INVERSE) == 0) {
                i++
                continue
            }
            if (cell.width == 2) {
                val (fgColor, _) = cellColors(cell, theme)
                val bold = cell.attrs and CellAttr.BOLD != 0
                runs.add(CachedTextRun(measureWideGlyph(cell.codePoint, fgColor, bold), i * cellW))
                i += 2
                continue
            }

            val (fgColor, _) = cellColors(cell, theme)
            val runStyle = cachedTextStyle(style, fgColor, cell.attrs and CellAttr.BOLD != 0)
            var j = i
            sb.setLength(0)
            while (j < buffer.cols) {
                val c2 = line.cells[j]
                if (c2.isWideTail || c2.fg != cell.fg || c2.attrs != cell.attrs) break
                if (c2.width != 1) break
                if (c2.codePoint == ' '.code && c2.attrs and (CellAttr.UNDERLINE or CellAttr.INVERSE) == 0) break
                sb.appendUnicodeCodePoint(c2.codePoint)
                j++
            }
            if (sb.isNotEmpty()) {
                runs.add(CachedTextRun(textMeasurer.measure(sb.toString(), runStyle), i * cellW))
            }
            i = if (j > i) j else i + 1
        }
        return LineText(runs)
    }

    // 触摸 → 终端鼠标事件（X10/SGR）：herdr/vim/htop 等 TUI 开启鼠标上报后，
    // 触摸映射为左键按下/拖拽/释放，滚动手势映射为滚轮。坐标为 1-based 格坐标。
    fun sendMouseEvent(
        btn: Int,
        col: Int,
        row: Int,
        release: Boolean,
    ) {
        val bytes =
            encodeMouseEvent(
                btn = btn,
                col = col,
                row = row,
                cols = buffer.cols,
                rows = buffer.rows,
                release = release,
                mouseSgr = buffer.mouseSgr,
                mouseUrxvt = buffer.mouseUrxvt,
            )
        if (bytes.isNotEmpty()) controller.sendBytes(bytes)
    }

    fun sendMouseWheelBatch(
        btn: Int,
        col: Int,
        row: Int,
        count: Int,
    ) {
        val bytes =
            encodeMouseWheelBatch(
                btn = btn,
                col = col,
                row = row,
                cols = buffer.cols,
                rows = buffer.rows,
                count = count,
                mouseSgr = buffer.mouseSgr,
                mouseUrxvt = buffer.mouseUrxvt,
            )
        if (bytes.isNotEmpty()) controller.sendBytes(bytes)
    }

    fun pointerCell(pos: Offset): Pair<Int, Int> =
        ((pos.x / currentCellW).toInt().coerceIn(0, buffer.cols - 1)) to
            scroll.rowAt(pos.y, currentCellH, buffer.rows, buffer.scrollbackSize())

    // 内容不足一屏时的填充空行：共享同一实例（只读），保证行缓存键稳定，
    // 避免每帧新建实例产生的缓存垃圾
    val emptyLine = remember(buffer.cols) { TerminalLine(buffer.cols) }

    // 尺寸或字号变化时重新计算行列并同步 PTY；sizeStable=false（上游布局
    // 未定，画布尺寸还是中间值）时全部跳过——稳定后 effect 重跑一次到位
    LaunchedEffect(canvasSize, cellW, cellH, sizeStable) {
        if (!sizeStable || canvasSize.width <= 0 || canvasSize.height <= 0) return@LaunchedEffect
        val cols = (canvasSize.width / cellW).toInt().coerceAtLeast(1)
        val rows = (canvasSize.height / cellH).toInt().coerceAtLeast(1)
        controller.resize(cols, rows, canvasSize.width, canvasSize.height)
        if (!readySent) {
            readySent = true
            onReady(cols, rows)
        }
    }

    Canvas(
        modifier
            // 软键盘弹出且光标被键盘区域遮住时向上平移，保证光标可见（不改变 PTY
            // 尺寸，避免全屏程序随键盘弹收反复重排）。工具栏/导航条常驻不平移；
            // 用户回看滚动时不平移。平移计算放在 graphicsLayer 块内：frame（输出）
            // 与 scrollOffset 的变化只触发 layer 更新，不再重组整个 TerminalView。
            .graphicsLayer {
                @Suppress("UNUSED_VARIABLE")
                val redraw = controller.frame
                val panUp =
                    if (!keyboardVisible || scroll.rowsAboveLive != 0 || size.height <= 0 || coveredBottomPx <= 0f) {
                        0f
                    } else {
                        val cursorBottomY =
                            (buffer.absCursorRow() - currentStartAbs(buffer, scroll.rowsAboveLive) + 1) * cellH
                        val visibleBottomY = size.height - coveredBottomPx
                        if (cursorBottomY > visibleBottomY) {
                            (cursorBottomY - visibleBottomY).coerceAtMost(size.height)
                        } else {
                            0f
                        }
                    }
                translationY = -panUp
            }.onSizeChanged { size ->
                canvasSize = size
            }
            // Defer mouse down until the gesture is known. A sustained touch
            // selects locally even when the TUI has enabled mouse reporting.
            .pointerInput(controller) {
                // 纵向滚轮手势的惯性：手指抬起后按速度持续发衰减滚轮，直到停下
                var wheelJob: Job? = null
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    // 手指落下即停惯性。必须在 awaitFirstDown 之后：awaitEachGesture
                    // 在上个手势块返回后立即重入本块（循环里先调 block 再等 all-up），
                    // 若先 cancel，刚启动的惯性会在同一帧被掐死（拖多少是多少）。
                    wheelJob?.cancel()
                    val mouseTracking = buffer.mouseTracking > 0
                    if (mouseTracking) {
                        down.consume()
                        if (scroll.rowsAboveLive != 0 && buffer.scrollbackSize() == 0) scroll.moveTo(0f, 0)
                    }
                    val downId = down.id
                    val selection = controller.selection
                    if (selection.isActive) {
                        selection.clear()
                        controller.frame++
                    }
                    var pendingEvent: PointerEvent? = null
                    if (down.type == PointerType.Touch) {
                        // Observe before scrollable and tap detection. Do not consume
                        // normal taps or swipes. Deliver the first move/up to the TUI below.
                        val first =
                            withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                var next = awaitPointerEvent(PointerEventPass.Initial)
                                while (next.changes.size == 1) {
                                    val finger = next.changes.first()
                                    if (!finger.pressed ||
                                        finger.id != downId ||
                                        (finger.position - down.position).getDistance() > viewConfiguration.touchSlop
                                    ) {
                                        break
                                    }
                                    next = awaitPointerEvent(PointerEventPass.Initial)
                                }
                                next
                            }
                        if (first == null) {
                            val startAbs = currentStartAbs(buffer, scroll.rowsAboveLive)
                            val (anchorCol, anchorRow) = pointerCell(down.position)
                            val origin = startAbs + anchorRow
                            val originalScreen = buffer.altScreen
                            selection.start(origin, anchorCol)
                            selection.extend(origin, buffer.cols - 1)
                            controller.frame++
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            var dragging = false
                            var completed = false
                            try {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    val change = event.changes.singleOrNull { it.id == downId } ?: break
                                    event.changes.forEach { it.consume() }
                                    if (event.changes.size != 1 || originalScreen != buffer.altScreen) break
                                    if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) dragging = true
                                    if (dragging) {
                                        val (x, y) = pointerCell(change.position)
                                        selection.extend(startAbs + y, x)
                                        controller.frame++
                                    }
                                    if (!change.pressed) {
                                        val text = selection.selectedText()
                                        if (text.isNotBlank()) {
                                            currentOnCopy(text)
                                            completed = true
                                        }
                                        break
                                    }
                                }
                            } finally {
                                if (!completed) {
                                    selection.clear()
                                    controller.frame++
                                }
                            }
                            return@awaitEachGesture
                        }
                        pendingEvent = first
                    }
                    if (!mouseTracking) return@awaitEachGesture
                    val downCell = pointerCell(down.position)
                    var (col, row) = downCell
                    // 手势方向（null=尚未判定）：按整体位移主导方向决定语义并锁定，
                    // 避免真实手指的横向抖动把纵向滚动误判成横向拖拽（herdr 会当
                    // 成选区并复制）。纵向主导 → 只发滚轮；横向主导 → 才发 Down+motion。
                    var vertical: Boolean? = null
                    var totalDx = 0f
                    var totalDy = 0f
                    // 延迟到手势意图明确后再发 Down：
                    //   - 轻点 → 按下+抬起同格（点击）
                    //   - 单指纵向拖拽 → 只发滚轮（不按下/抬起）：herdr 对"按下后在其他格抬起"
                    //     会判成拖拽选区并复制 → OSC 52 → app 反复弹「远端已写入剪贴板」
                    //   - 横向/多指拖拽 → 补发 Down + drag-motion + Up
                    var downSent = false
                    var sentMotion = false
                    var sentWheel = false

                    fun sendDownIfNeeded() {
                        if (!downSent) {
                            downSent = true
                            sendMouseEvent(0, downCell.first, downCell.second, release = false)
                        }
                    }
                    val stepPx = if (currentLargeWindow) minOf(currentCellH, Sizes.TabletWheelStep.toPx()) else currentCellH
                    val wheel = TerminalWheel(stepPx)
                    var target = downCell
                    val originalScreen = buffer.altScreen

                    fun scheduleWheel() {
                        if (wheelJob?.isActive == true || (!wheel.ready && !wheel.moving)) return
                        wheelJob =
                            wheelScope.launch {
                                var previous = 0L
                                while (wheel.ready || wheel.moving) {
                                    val now = withFrameNanos { it }
                                    if (buffer.mouseTracking == 0 || originalScreen != buffer.altScreen) break
                                    if (previous != 0L) wheel.advance((now - previous) / 1_000_000_000f)
                                    previous = now
                                    val ticks = wheel.drain()
                                    if (ticks != 0) {
                                        // Row 0 is Herdr's tab strip. Never spin over it.
                                        sendMouseWheelBatch(if (ticks > 0) 64 else 65, target.first, maxOf(target.second, 1), abs(ticks))
                                    }
                                }
                            }
                    }
                    var prevX = down.position.x
                    var prevY = down.position.y
                    var lastPos = down.position
                    // 最近事件时间/位置窗口，用于估算手指抬起时的速度
                    val recent = ArrayDeque<Pair<Long, Float>>()
                    var movedCell = false
                    var multiTouch = false
                    while (true) {
                        val event = pendingEvent ?: awaitPointerEvent()
                        pendingEvent = null
                        // 第二根手指参与 → 切换为鼠标拖拽语义
                        if (event.changes.count { it.pressed } > 1) multiTouch = true
                        val change = event.changes.firstOrNull { it.id == downId }
                        if (change == null) {
                            // 指针因防误触/系统手势取消从事件列表消失：补发释放并退出，防永久死循环
                            if (downSent) {
                                val (uc, ur) = pointerCell(lastPos)
                                sendMouseEvent(0, uc, ur, release = true)
                            }
                            break
                        }
                        // 以 pressed 状态判断结束而非 changedToUp()：极快的点击可能被 Compose
                        // 合并为单帧（down+up 同帧时 previousPressed=false，changedToUp 永不成立），
                        // 否则释放事件丢失、手势循环卡死，后续点击全被吞。
                        if (!change.pressed) {
                            if (downSent) {
                                val upPos = if (movedCell && sentMotion) change.position else down.position
                                val (uc, ur) = pointerCell(upPos)
                                sendMouseEvent(0, uc, ur, release = true)
                            } else if (!sentWheel) {
                                // 纯轻点（无位移、无滚轮）：补发同格按下+抬起，保证点击语义
                                val (uc, ur) = pointerCell(down.position)
                                sendMouseEvent(0, uc, ur, release = false)
                                sendMouseEvent(0, uc, ur, release = true)
                            } else {
                                // 纵向滚轮手势：按手指抬起速度补惯性滚轮（基于真实流逝时间衰减，
                                // 并限制初速度、总时长与总档位，避免大屏掉帧时无限雪崩发包）
                                val velocityY =
                                    if (recent.size >= 2 && change.uptimeMillis - recent.last().first < 80L) {
                                        val newest = recent.last()
                                        val oldest = recent.first()
                                        val dtMs = (newest.first - oldest.first).coerceAtLeast(16L)
                                        (newest.second - oldest.second) * 1000f / dtMs
                                    } else {
                                        0f
                                    }
                                wheel.fling(velocityY)
                                scheduleWheel()
                            }
                            break
                        }
                        change.consume()
                        val dx = change.position.x - prevX
                        val dy = change.position.y - prevY
                        prevX = change.position.x
                        prevY = change.position.y
                        lastPos = change.position
                        recent.addLast(change.uptimeMillis to change.position.y)
                        // 只保留最近 ~150ms 的事件：长按后拖动时，长按期的静止事件
                        // 会稀释速度估算（长按 500ms + 快速拖动 → 平均速度接近 0），
                        // 惯性就永远不触发。按时间裁剪后速度反映真实拖动速度。
                        val nowMs = change.uptimeMillis
                        while (recent.isNotEmpty() && nowMs - recent.first().first > 150L) {
                            recent.removeFirst()
                        }
                        totalDx += dx
                        totalDy += dy
                        // 位移超过阈值后判定方向并锁定（横向抖动不改变纵向手势）
                        if (vertical == null &&
                            !multiTouch &&
                            (abs(totalDx) >= currentCellW || abs(totalDy) >= stepPx)
                        ) {
                            vertical = abs(totalDy) >= abs(totalDx)
                        }
                        val (nc, nr) = pointerCell(change.position)
                        if (nc != col || nr != row) {
                            col = nc
                            row = nr
                            movedCell = true
                            // 横向主导/多指 → 鼠标拖拽（分割线、选区）；纵向主导 → 已换算滚轮
                            val wantMotion = buffer.mouseTracking >= 1002 && (multiTouch || vertical == false)
                            if (wantMotion) {
                                sendDownIfNeeded()
                                sendMouseEvent(32, col, row, release = false)
                                sentMotion = true
                            }
                        }
                        if (!multiTouch && vertical != false) {
                            wheel.drag(dy)
                            if (vertical == true && wheel.ready) {
                                target = nc to nr
                                scheduleWheel()
                                sentWheel = true
                            }
                        }
                    }
                }
            }.pointerInput(Unit) {
                detectTapGestures(
                    onTap = tap@{ pos ->
                        // TUI 鼠标模式：点击事件由上面的鼠标 handler 全权上报，本地不拦截
                        if (buffer.mouseTracking > 0) return@tap
                        val (col, row) = pointerCell(pos)
                        val absRow = currentStartAbs(buffer, scroll.rowsAboveLive) + row
                        var opened = false
                        if (absRow in 0 until buffer.totalLines()) {
                            val imgPlacement = buffer.images.findPlacementAt(absRow, col)
                            val imgBytes = imgPlacement?.let { buffer.images.getImage(it.imageId)?.bytes }
                            if (imgBytes != null) {
                                currentOnOpenImage(imgBytes)
                                opened = true
                            }
                        }
                        if (!opened && absRow in 0 until buffer.totalLines()) {
                            when (val target = TerminalLinkDetector.detectAt(buffer.absLine(absRow), col)) {
                                is TerminalTapTarget.Url ->
                                    if (isSafeLinkScheme(target.url)) {
                                        val localhostMatch =
                                            Regex("^(https?://)(?:localhost|127\\.0\\.0\\.1|0\\.0\\.0\\.0):(\\d+)(.*)$", RegexOption.IGNORE_CASE)
                                                .matchEntire(target.url)
                                        val finalUrl =
                                            if (localhostMatch != null) {
                                                val remotePort = localhostMatch.groupValues[2].toIntOrNull()
                                                val fwd =
                                                    remotePort?.takeIf { it in 1..65535 }?.let {
                                                        controller.startPortForward(it)
                                                    }
                                                if (fwd != null) {
                                                    "${localhostMatch.groupValues[1]}127.0.0.1:${fwd.localPort}${localhostMatch.groupValues[3]}"
                                                } else {
                                                    target.url
                                                }
                                            } else {
                                                target.url
                                            }
                                        uriHandler.openUri(finalUrl)
                                        opened = true
                                    }
                                is TerminalTapTarget.FilePath -> {
                                    currentOnOpenPath(target.path)
                                    opened = true
                                }
                                null -> Unit
                            }
                        }
                        // 点空白处收起选区
                        if (!opened && controller.selection.isActive) {
                            controller.selection.clear()
                        }
                    },
                    onDoubleTap = tap@{ pos ->
                        // TUI 鼠标模式（herdr/vim 等）：选区由远端自己管理，
                        // 本地双击选词会与远端选区冲突，且长按/慢滑误触会整行复制
                        if (buffer.mouseTracking > 0) return@tap
                        // 双击选词并复制
                        val (col, row) = pointerCell(pos)
                        val absRow = currentStartAbs(buffer, scroll.rowsAboveLive) + row
                        if (absRow < buffer.totalLines()) {
                            val line = buffer.absLine(absRow)

                            fun isWordCell(idx: Int): Boolean {
                                val c = line.cells[idx]
                                if (c.isWideTail) return false
                                val cp = c.codePoint
                                return cp < 128 && (cp.toChar().isLetterOrDigit() || cp.toChar() in "._-~/:@%")
                            }
                            if (isWordCell(col)) {
                                var s = col
                                while (s > 0 && isWordCell(s - 1)) s--
                                var e = col
                                while (e < buffer.cols - 1 && isWordCell(e + 1)) e++
                                controller.selection.start(absRow, s)
                                controller.selection.extend(absRow, e)
                                val text = controller.selection.selectedText()
                                if (text.isNotEmpty()) {
                                    controller.frame++
                                    currentOnCopy(text)
                                }
                            }
                        }
                    },
                )
            }
            // 滚动回看：scrollable 自带 fling 惯性衰减；
            // delta 为手指拖动方向（下滑 delta>0 → 内容跟手下移 → 看历史 → scrollOffset 增大）
            .scrollable(
                orientation = Orientation.Vertical,
                state =
                    rememberScrollableState { delta ->
                        // TUI 鼠标模式：手势由上面的鼠标 handler 全权处理（避免拖拽既发
                        // drag-motion 又发滚轮的混合序列），本地滚动只在非鼠标模式生效
                        if (buffer.mouseTracking > 0) return@rememberScrollableState delta
                        // DECSET 1007 alternate scroll：备用屏里没有回看可滚，
                        // 滚动手势转成方向键交给远端全屏程序（less/vim 等）
                        if (buffer.altScreen && buffer.alternateScroll) {
                            keyScrollPx += delta
                            val rows = (keyScrollPx / cellH).toInt()
                            if (rows != 0) {
                                val key = if (rows > 0) "\u001b[B" else "\u001b[A"
                                repeat(kotlin.math.abs(rows)) {
                                    controller.sendBytes(key.encodeToByteArray())
                                }
                                keyScrollPx -= rows * cellH
                            }
                            return@rememberScrollableState delta
                        }
                        scroll.scrollBy(delta, cellH, buffer.scrollbackSize())
                    },
            )
            // 滚动条拖动：仅右边缘命中时消费事件，其余交给 scrollable。
            // 鼠标模式下让位（TUI 的 UI 元素可能在右边缘，如 herdr 的 tab 按钮）；
            // 默认 requireUnconsumed=true：上游鼠标处理已消费的事件不再触发。
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    if (buffer.mouseTracking > 0) return@awaitEachGesture
                    val barZone = size.width - 24.dp.toPx()
                    if (down.position.x >= barZone && buffer.scrollbackSize() > 0) {
                        drag(down.id) { change ->
                            val sb = buffer.scrollbackSize()
                            val h = latestCanvasSize.height
                            if (sb > 0 && h > 0) {
                                val total = buffer.totalLines().toFloat()
                                val trackH = h.toFloat()
                                val thumbH = (buffer.rows / total * trackH).coerceAtLeast(24f)
                                val track = (trackH - thumbH).coerceAtLeast(1f)
                                val ratio = ((change.position.y - thumbH / 2f) / track).coerceIn(0f, 1f)
                                scroll.moveTo((1f - ratio) * sb, sb)
                            }
                            change.consume()
                        }
                    }
                }
            }.drawWithContent {
                @Suppress("UNUSED_VARIABLE")
                val redraw = controller.frame
                // The cached layer includes one extra row. Clip it at the fixed grid edges.
                clipRect(bottom = minOf(size.height, buffer.rows * cellH)) {
                    this@drawWithContent.drawContent()
                }
                val history = buffer.scrollbackSize()
                if (history > 0) {
                    val trackH = (size.height - 4f).coerceAtLeast(1f)
                    val thumbH = (buffer.rows.toFloat() / buffer.totalLines() * trackH).coerceIn(minOf(24f, trackH), trackH)
                    val thumbY = (1f - scroll.position(history) / history) * (trackH - thumbH)
                    val barX = size.width - 10f
                    drawRect(theme.foreground().copy(alpha = 0.12f), Offset(barX, 2f), Size(6f, trackH))
                    drawRect(theme.foreground().copy(alpha = 0.45f), Offset(barX, 2f + thumbY), Size(6f, thumbH))
                }
            }.graphicsLayer {
                @Suppress("UNUSED_VARIABLE")
                val redraw = controller.frame
                translationY = -scroll.clippedPx(cellH, buffer.scrollbackSize())
            },
    ) {
        // 观察重绘序号触发 redraw（否则 Compose 会因 draw 内容未变而跳过重绘）
        @Suppress("UNUSED_VARIABLE")
        val redraw = controller.frame

        // 每次绘制都基于最新 buffer/滚动位置计算可视区
        val scrollback = buffer.scrollbackSize()
        val offset = scroll.rowsAboveLive.coerceIn(0, scrollback)
        val totalLines = buffer.totalLines()
        val startAbs = (totalLines - buffer.rows - offset).coerceAtLeast(0)

        // 背景（alpha 恒为 1，仅用于消费 redraw 以建立重绘观察）
        drawRect(theme.background().copy(alpha = if (redraw >= 0L) 1f else 1f))

        val visibleRows = if (offset > 0) buffer.rows + 1 else buffer.rows
        val lines = ArrayList<TerminalLine>(visibleRows)
        for (r in 0 until visibleRows) {
            val abs = startAbs + r
            lines.add(if (abs < totalLines) buffer.absLine(abs) else emptyLine)
        }

        // 键盘弹起/字号变化时，canvas 尺寸与 buffer 行列数存在一帧的瞬态不一致，
        // 越界绘制文本会导致 drawText 内部约束为负而崩溃，这里统一跳过越界文本。
        fun drawTextInBounds(
            text: String,
            topLeft: Offset,
            textStyle: TextStyle,
        ) {
            if (topLeft.x < 0f || topLeft.y < 0f || topLeft.x >= size.width || topLeft.y >= visibleRows * cellH) return
            drawText(textMeasurer = textMeasurer, text = text, topLeft = topLeft, style = textStyle)
        }

        // 缓存布局的回放版本：跳过测量，直接画 TextLayoutResult
        fun drawLayoutInBounds(
            run: CachedTextRun,
            topLeft: Offset,
        ) {
            if (topLeft.x < 0f || topLeft.y < 0f || topLeft.x >= size.width || topLeft.y >= visibleRows * cellH) return
            drawText(textLayoutResult = run.layout, topLeft = topLeft)
        }

        // 背景色 run
        for (r in lines.indices) {
            val line = lines[r]
            val y = r * cellH
            var i = 0
            while (i < buffer.cols) {
                val cell = line.cells[i]
                val bgRaw = cell.bg
                var j = i
                while (j < buffer.cols && line.cells[j].bg == bgRaw) j++
                if (bgRaw != DEFAULT_BG) {
                    val (_, bgColor) = cellColors(cell, theme)
                    drawRect(
                        color = bgColor,
                        topLeft = Offset(i * cellW, y),
                        size = Size((j - i) * cellW, cellH),
                    )
                }
                i = j
            }
        }

        // 文本 run：按行 (identity, version) 缓存测量结果——未变行只回放布局，
        // 滚动时整屏内容平移几乎全部命中缓存，不再每帧全屏文本重排
        for (r in lines.indices) {
            val line = lines[r]
            val y = r * cellH
            val lineText =
                lineTextCache.get(line) ?: run {
                    val measured = if (buffer.mouseTracking > 0) redrawnLines.getOrMeasure(line, ::measureLineText) else measureLineText(line)
                    lineTextCache.put(line, measured)
                    measured
                }
            for (run in lineText.runs) {
                drawLayoutInBounds(run, Offset(run.x, y + textTop))
            }
        }

        // 下划线
        for (r in lines.indices) {
            val line = lines[r]
            val y = r * cellH
            var i = 0
            while (i < buffer.cols) {
                val cell = line.cells[i]
                if (cell.attrs and CellAttr.UNDERLINE != 0 && !cell.isWideTail) {
                    var j = i
                    while (j < buffer.cols &&
                        line.cells[j].attrs and CellAttr.UNDERLINE != 0 &&
                        !line.cells[j].isWideTail
                    ) {
                        j++
                    }
                    val (fgColor, _) = cellColors(cell, theme)
                    drawRect(
                        color = fgColor,
                        topLeft = Offset(i * cellW, y + cellH - 2f),
                        size = Size((j - i) * cellW, 1.5f),
                    )
                    i = j
                } else {
                    i++
                }
            }
        }

        // OSC 8 超链接下划线（与 SGR 下划线分开画，避免依赖属性位）
        for (r in lines.indices) {
            val line = lines[r]
            val y = r * cellH
            var i = 0
            while (i < buffer.cols) {
                val cell = line.cells[i]
                if (cell.link != null && !cell.isWideTail) {
                    var j = i
                    while (j < buffer.cols && line.cells[j].link == cell.link && !line.cells[j].isWideTail) j++
                    val (fgColor, _) = cellColors(cell, theme)
                    drawRect(
                        color = fgColor.copy(alpha = 0.65f),
                        topLeft = Offset(i * cellW, y + cellH - 2f),
                        size = Size((j - i) * cellW, 1.5f),
                    )
                    i = j
                } else {
                    i++
                }
            }
        }

        // 搜索命中高亮
        if (searchMatches.isNotEmpty()) {
            val endAbs = startAbs + visibleRows
            searchMatches.forEachIndexed { idx, match ->
                if (match.absRow in startAbs until endAbs) {
                    val r = match.absRow - startAbs
                    val highlightColor =
                        if (idx == activeSearchMatchIndex) {
                            Color(0xBBFF9800)
                        } else {
                            Color(0x55FFEB3B)
                        }
                    drawRect(
                        color = highlightColor,
                        topLeft = Offset(match.startCol * cellW, r * cellH),
                        size = Size((match.endCol - match.startCol + 1) * cellW, cellH),
                    )
                }
            }
        }

        // 内联图片（iTerm2 OSC 1337 / Kitty Graphics APC）
        val visibleImages = buffer.images.placementsInViewport(startAbs, startAbs + visibleRows)
        if (decodedImages.isNotEmpty()) {
            val iter = decodedImages.keys.iterator()
            while (iter.hasNext()) {
                val data = iter.next()
                if (buffer.images.getImage(data.id) !== data) iter.remove()
            }
        }
        if (visibleImages.isNotEmpty()) {
            for (p in visibleImages) {
                val data = buffer.images.getImage(p.imageId) ?: continue
                val bmp = decodedImages.getOrPut(data) { decodeImage(data.bytes) } ?: continue
                val boxW = (p.cols * cellW).coerceAtLeast(1f)
                val boxH = (p.sourceRows * cellH).coerceAtLeast(1f)
                val src = p.source
                if (src.x >= bmp.width || src.y >= bmp.height) continue
                val width = minOf(src.width.takeIf { it > 0 } ?: bmp.width, bmp.width - src.x)
                val height = minOf(src.height.takeIf { it > 0 } ?: bmp.height, bmp.height - src.y)
                val scale = minOf(boxW / width, boxH / height)
                val drawW = (width * scale).toInt().coerceAtLeast(1)
                val drawH = (height * scale).toInt().coerceAtLeast(1)
                val dstX = (p.col * cellW).toInt()
                val top = (p.absRow - startAbs) * cellH
                val dstY = (top - p.sourceRow * cellH).toInt()
                clipRect(top = top, bottom = top + p.rows * cellH) {
                    drawImage(
                        image = bmp,
                        srcOffset = IntOffset(src.x, src.y),
                        srcSize = IntSize(width, height),
                        dstOffset = IntOffset(dstX, dstY),
                        dstSize = IntSize(drawW, drawH),
                    )
                }
            }
        }

        // 选区按复制时同一份行范围绘制，向上拖选和中文宽字符也能对齐。
        if (controller.selection.isActive) {
            for (r in 0 until visibleRows) {
                val cols = controller.selection.columnsAt(startAbs + r) ?: continue
                drawRect(
                    theme.selection(),
                    Offset(cols.first * cellW, r * cellH),
                    Size((cols.last - cols.first + 1) * cellW, cellH),
                )
            }
        }

        // 光标
        val cursorAbs = buffer.absCursorRow()
        val cursorScreenRow = cursorAbs - startAbs
        // 协议显隐（DECSET 25）与渲染闪烁相位叠加：
        // 稳态样式（2/4/6）常亮，闪烁样式按相位交替
        val steadyCursor = buffer.cursorStyle == 2 || buffer.cursorStyle == 4 || buffer.cursorStyle == 6
        if (buffer.cursorVisible &&
            cursorScreenRow in 0 until visibleRows &&
            (steadyCursor || controller.cursorBlinkPhase)
        ) {
            val cursorColor =
                if (buffer.cursorColor != DEFAULT_CURSOR) {
                    Color(0xFF000000.toInt() or buffer.cursorColor)
                } else {
                    theme.cursor()
                }
            val cursorColPx = buffer.cursorCol * cellW
            val cursorRowPx = cursorScreenRow * cellH
            when (buffer.cursorStyle) {
                // DECSCUSR：下划线 / 竖线光标
                3, 4 ->
                    drawRect(
                        color = cursorColor,
                        topLeft = Offset(cursorColPx, cursorRowPx + cellH - 2f),
                        size = Size(cellW, 2f),
                    )
                5, 6 ->
                    drawRect(
                        color = cursorColor,
                        topLeft = Offset(cursorColPx, cursorRowPx),
                        size = Size(2f, cellH),
                    )
                else -> {
                    drawRect(
                        color = cursorColor,
                        topLeft = Offset(cursorColPx, cursorRowPx),
                        size = Size(cellW, cellH),
                    )
                    // 块状光标下的字符反色显示（下划线/竖线光标不遮挡字符）
                    if (cursorAbs in 0 until totalLines) {
                        val line = buffer.absLine(cursorAbs)
                        if (buffer.cursorCol < buffer.cols) {
                            val cell = line.cells[buffer.cursorCol]
                            if (!cell.isWideTail && cell.codePoint != ' '.code) {
                                val (fg, bg) = cellColors(cell, theme)
                                drawTextInBounds(
                                    codePointToString(cell.codePoint),
                                    Offset(cursorColPx, cursorRowPx + textTop),
                                    (if (cell.width == 2) wideStyle else style)
                                        .copy(color = bg, fontWeight = runFontWeight(cell.attrs)),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
