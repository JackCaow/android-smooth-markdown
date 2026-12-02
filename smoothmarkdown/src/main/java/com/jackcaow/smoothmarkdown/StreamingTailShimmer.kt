package com.jackcaow.smoothmarkdown

import android.icu.text.BreakIterator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.TextLayoutResult
import com.jackcaow.smoothmarkdown.ast.BlockQuote
import com.jackcaow.smoothmarkdown.ast.BulletList
import com.jackcaow.smoothmarkdown.ast.Heading
import com.jackcaow.smoothmarkdown.ast.ListItem
import com.jackcaow.smoothmarkdown.ast.Markup
import com.jackcaow.smoothmarkdown.ast.OrderedList
import com.jackcaow.smoothmarkdown.ast.Paragraph
import com.jackcaow.smoothmarkdown.ast.TaskListItemMarker
import kotlinx.coroutines.channels.Channel

/** Fades in new glyphs in the stream's last prose line from left to right. */
@Composable
fun MarkdownStreamingTailShimmer(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalMarkdownStreamingTailShimmer provides true, content = content)
}

internal val LocalMarkdownStreamingTailShimmer = compositionLocalOf { false }
internal val LocalStreamingTailText = compositionLocalOf<Markup?> { null }
@get:JvmSynthetic
internal val LocalStreamingGlyphReveal = compositionLocalOf<StreamingGlyphReveal?> { null }
private const val StreamingTailFadeMillis = 910
private const val GlyphFadeMillis = 580
private const val GlyphStaggerMillis = 45
private const val MaxStaggerMillis = 250

// Use the document that is actually visible during asynchronous parser publication.
internal fun streamingTailText(node: Markup?): Markup? = when (node) {
    is Heading, is Paragraph -> node
    is BlockQuote, is BulletList, is OrderedList, is ListItem ->
        streamingTailText(node.children().lastOrNull { it !is TaskListItemMarker })
    else -> null
}

@Composable
internal fun streamingTailShimmer(
    enabled: Boolean,
    foreground: Color,
    layout: () -> TextLayoutResult?,
): Modifier {
    if (!enabled) return Modifier
    val reveal = LocalStreamingGlyphReveal.current ?: return Modifier
    val tail = LocalStreamingTailText.current ?: return Modifier
    val position = tail.sourceSpans.firstOrNull()?.inputIndex
        ?: LocalReaderSelectionSourceOrder.current[tail]?.let { -it - 1 }
        ?: return Modifier
    val layerPaint = remember { Paint() }
    val maskColor = foreground.copy(alpha = 1f)
    return Modifier.drawWithContent {
        val result = layout()
        if (result == null || !reveal.animationsEnabled) {
            drawContent()
            return@drawWithContent
        }
        val now = reveal.timeMillis
        val glyphs = reveal.updateLayout(position, result, now)
        val fading = glyphs.filter { now - it.startsAt < GlyphFadeMillis }
        if (fading.isEmpty()) {
            drawContent()
            return@drawWithContent
        }

        // Isolate only the affected rows. The original text, links, and layout stay in place.
        val bounds = Rect(0f, fading.minOf { it.bounds.top }, size.width, fading.maxOf { it.bounds.bottom })
        clipRect(bounds.left, bounds.top, bounds.right, bounds.bottom, clipOp = ClipOp.Difference) {
            this@drawWithContent.drawContent()
        }
        clipRect(bounds.left, bounds.top, bounds.right, bounds.bottom) {
            val canvas = drawContext.canvas
            canvas.saveLayer(bounds, layerPaint)
            try {
                this@drawWithContent.drawContent()
                for (glyph in fading) {
                    drawPath(glyph.path, maskColor, alpha = 1f - glyph.opacityAt(now), blendMode = BlendMode.DstOut)
                }
            } finally {
                canvas.restore()
            }
        }
    }
}

// The publisher replaces mutable tail blocks. Their Compose keys cannot own the fade.
@JvmSynthetic
@Composable
internal fun rememberStreamingGlyphReveal(streamIdentity: Any): StreamingGlyphReveal {
    val reveal = remember(streamIdentity) { StreamingGlyphReveal() }
    LaunchedEffect(reveal) { reveal.animate(coroutineContext[MotionDurationScale]) }
    return reveal
}

internal class StreamingGlyphReveal {
    private val frameRequests = Channel<Unit>(Channel.CONFLATED)
    private val frameTime = mutableLongStateOf(0L)
    private var durationScale by mutableStateOf<MotionDurationScale?>(null)
    private var position: Int? = null
    private var source = ""
    private var layout: TextLayoutResult? = null
    private val starts = mutableListOf<GlyphStart>()
    private var laidOut: List<FadingGlyph> = emptyList()

    val timeMillis: Long get() = frameTime.longValue / 1_000_000
    val animationsEnabled: Boolean get() = (durationScale?.scaleFactor ?: 1f) > 0f

    suspend fun animate(scale: MotionDurationScale?) {
        durationScale = scale
        for (request in frameRequests) {
            var deadline = timeMillis + StreamingTailFadeMillis
            var previousFrame = withFrameNanos { it }
            while (timeMillis < deadline) {
                withFrameNanos { frame ->
                    val factor = durationScale?.scaleFactor ?: 1f
                    if (factor > 0f) {
                        frameTime.longValue += ((frame - previousFrame) / factor).toLong()
                        if (frameRequests.tryReceive().isSuccess) deadline = timeMillis + StreamingTailFadeMillis
                    } else {
                        frameTime.longValue = deadline * 1_000_000
                    }
                    previousFrame = frame
                }
            }
        }
    }

    fun updateLayout(position: Int, result: TextLayoutResult, now: Long): List<FadingGlyph> {
        if (this.position != position) {
            this.position = position
            source = ""
            starts.clear()
            layout = null
        }
        if (layout === result) return laidOut
        layout = result
        val text = result.layoutInput.text.text
        val commonLength = if (text.startsWith(source)) source.length else text.commonPrefixWith(source).length
        starts.removeAll { it.end > commonLength || now - it.time >= GlyphFadeMillis }
        if (text.length > commonLength) {
            val tail = (result.lineCount - 1 downTo 0).firstOrNull {
                result.getLineStart(it) < result.getLineEnd(it, visibleEnd = true)
            }
            if (tail != null) append(result, text, tail, commonLength, now)
            if (starts.isNotEmpty()) frameRequests.trySend(Unit)
        }
        source = text
        laidOut = starts.mapNotNull { glyph ->
            val path = result.getPathForRange(glyph.start, glyph.end)
            val bounds = path.getBounds()
            if (bounds.width <= 0f || bounds.height <= 0f) null else FadingGlyph(path, bounds, glyph.time)
        }
        return laidOut
    }

    private fun append(result: TextLayoutResult, text: String, line: Int, previousLength: Int, now: Long) {
        val start = result.getLineStart(line)
        val end = result.getLineEnd(line, visibleEnd = true)
        val boundaries = BreakIterator.getCharacterInstance().apply { setText(text) }
        val newGlyphs = mutableListOf<Pair<IntRange, Float>>()
        var cursor = start
        while (cursor < end) {
            val next = boundaries.following(cursor).coerceIn(cursor + 1, end)
            if (next > previousLength && !text.substring(cursor, next).isBlank()) {
                val bounds = result.getPathForRange(cursor, next).getBounds()
                if (bounds.width > 0f && result.placeholderRects.none { it?.overlaps(bounds) == true }) {
                    newGlyphs += (cursor until next) to bounds.center.x
                }
            }
            cursor = next
        }

        // Once scheduled, existing glyphs keep their timing through new bursts and reflow.
        val deadline = now + MaxStaggerMillis
        val previousOnLine = starts.lastOrNull { it.start in start until end }
        val first = previousOnLine?.let { (it.time + GlyphStaggerMillis).coerceIn(now, deadline) } ?: now
        val interval = minOf(GlyphStaggerMillis.toLong(), (deadline - first) / (newGlyphs.size - 1).coerceAtLeast(1))
        for ((rank, glyph) in newGlyphs.sortedBy { it.second }.withIndex()) {
            starts += GlyphStart(glyph.first.first, glyph.first.last + 1, first + rank * interval)
        }
    }

    private data class GlyphStart(val start: Int, val end: Int, val time: Long)
}

internal data class FadingGlyph(val path: Path, val bounds: Rect, val startsAt: Long) {
    fun opacityAt(time: Long): Float {
        val progress = ((time - startsAt).toFloat() / GlyphFadeMillis).coerceIn(0f, 1f)
        val eased = progress * progress * (3f - 2f * progress)
        return 0.32f + 0.68f * eased
    }
}
