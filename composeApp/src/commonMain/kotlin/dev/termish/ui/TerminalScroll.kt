package dev.termish.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import dev.termish.data.AppSettings
import dev.termish.term.TerminalLine
import dev.termish.ui.theme.Sizes
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.round

@Composable
internal fun isLargeTerminalWindow(): Boolean {
    val size = LocalWindowInfo.current.containerSize
    return minOf(size.width, size.height) >= with(LocalDensity.current) { Sizes.LargeTerminalWindow.toPx() }
}

internal fun AppSettings.fontForTerminal(large: Boolean): Int {
    if (!large) return terminalFontSize
    return terminalLargeFontSize ?: terminalFontSize.takeUnless { it == 12 } ?: 15
}

/**
 * Distance from live output in rows. The canvas observes only [rowsAboveLive].
 * The fractional part translates its cached drawing, without laying out glyphs on each pixel.
 */
internal class TerminalScroll {
    var rowsAboveLive by mutableIntStateOf(0)
        private set
    private var clippedRows by mutableFloatStateOf(0f)

    fun position(history: Int): Float = (rowsAboveLive - clippedRows).coerceIn(0f, history.toFloat())

    fun moveTo(
        rows: Float,
        history: Int,
    ) {
        val clamped = rows.coerceIn(0f, history.toFloat())
        rowsAboveLive = ceil(clamped).toInt()
        clippedRows = rowsAboveLive - clamped
    }

    fun scrollBy(
        deltaPx: Float,
        height: Float,
        history: Int,
    ): Float {
        val before = position(history)
        val next = before + deltaPx / height
        moveTo(next, history)
        return if (next in 0f..history.toFloat()) deltaPx else (position(history) - before) * height
    }

    // Whole-pixel translations keep small glyphs sharp. Use exactly the same rounding for taps.
    fun clippedPx(
        height: Float,
        history: Int,
    ): Float = if (rowsAboveLive in 1..history) round(clippedRows * height) else 0f

    fun rowAt(
        y: Float,
        height: Float,
        visibleRows: Int,
        history: Int,
    ): Int {
        val clip = clippedPx(height, history)
        val last = if (clip > 0f) visibleRows else visibleRows - 1
        return ((y + clip) / height).toInt().coerceIn(0, last)
    }
}

/** Only retain the most recent frame of wheel motion. Do not replay a backlog after a stall. */
internal class TerminalWheel(
    private val stepPx: Float,
) {
    private companion object {
        const val MAX_BATCH = 6
        const val DECAY_PER_SECOND = 3.87f
    }

    private var pending = 0f
    private var velocity = 0f
    private var elapsed = 0f
    private var remaining = 24
    val moving get() = velocity != 0f
    val ready get() = abs(pending) >= 1f

    fun drag(deltaPx: Float) {
        if (pending * deltaPx < 0f) pending = 0f
        pending = (pending + deltaPx / stepPx).coerceIn(-MAX_BATCH.toFloat(), MAX_BATCH.toFloat())
    }

    fun fling(pxPerSecond: Float) {
        // Slow, deliberate scrolling should stop with the finger.
        velocity = (pxPerSecond / stepPx).coerceIn(-90f, 90f).takeIf { abs(it) >= 20f } ?: 0f
    }

    fun advance(seconds: Float) {
        if (!moving) return
        elapsed += seconds
        if (elapsed > 0.55f || seconds > 0.1f) {
            velocity = 0f
            return
        }
        // Integrate exponential decay over the actual interval, including 90/120/144 Hz.
        val decay = exp(-DECAY_PER_SECOND * seconds)
        pending += velocity * (1f - decay) / DECAY_PER_SECOND
        velocity *= decay
        if (abs(velocity) < 2f) velocity = 0f
    }

    fun drain(): Int {
        val whole = pending.toInt()
        pending -= whole
        val limit = if (moving) minOf(remaining, MAX_BATCH) else MAX_BATCH
        val count = whole.coerceIn(-limit, limit)
        if (moving) {
            remaining -= abs(count)
            if (remaining == 0) velocity = 0f
        }
        return count
    }
}

/**
 * Full-screen TUIs often repaint the same text one row higher on every wheel event.
 * Look up missed row layouts by visual content. The scratch array stays private and
 * the full key is compared, so mutable cells and hash collisions cannot reuse stale text.
 */
internal class RedrawnLineCache<T : Any> {
    private val entries = LinkedHashMap<Int, Pair<IntArray, T>>()
    private var scratch = IntArray(0)

    fun getOrMeasure(
        line: TerminalLine,
        measure: (TerminalLine) -> T,
    ): T {
        val size = line.cells.size * 5
        if (scratch.size != size) scratch = IntArray(size)
        var index = 0
        for (cell in line.cells) {
            scratch[index++] = cell.codePoint
            scratch[index++] = cell.attrs
            scratch[index++] = cell.fg
            scratch[index++] = cell.bg
            scratch[index++] = if (cell.isWideTail) -1 else cell.width
        }
        val key = scratch.contentHashCode()
        val entry = entries[key]
        if (entry != null && entry.first.contentEquals(scratch)) return entry.second

        val result = measure(line)
        if (entries.size >= 128) entries.remove(entries.keys.first())
        entries[key] = scratch.copyOf() to result
        return result
    }
}
