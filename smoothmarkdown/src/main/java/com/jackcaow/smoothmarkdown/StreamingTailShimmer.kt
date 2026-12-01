package com.jackcaow.smoothmarkdown

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import com.jackcaow.smoothmarkdown.ast.BlockQuote
import com.jackcaow.smoothmarkdown.ast.BulletList
import com.jackcaow.smoothmarkdown.ast.Heading
import com.jackcaow.smoothmarkdown.ast.ListItem
import com.jackcaow.smoothmarkdown.ast.Markup
import com.jackcaow.smoothmarkdown.ast.OrderedList
import com.jackcaow.smoothmarkdown.ast.Paragraph
import com.jackcaow.smoothmarkdown.ast.TaskListItemMarker

/** Enables a draw-only sweep on the latest laid-out prose line of [StreamMarkdown].
 * Static readers, documents whose stream is complete, and custom blocks are unaffected.
 */
@Composable
fun MarkdownStreamingTailShimmer(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalMarkdownStreamingTailShimmer provides true, content = content)
}

internal val LocalMarkdownStreamingTailShimmer = compositionLocalOf { false }
internal val LocalStreamingTailText = compositionLocalOf<Markup?> { null }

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
    val phase = rememberInfiniteTransition(label = "markdown-tail-shimmer").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 1500, easing = LinearEasing)),
        label = "markdown-tail-sweep",
    )
    return Modifier.drawWithContent {
        drawContent()
        val result = layout() ?: return@drawWithContent
        val line = result.lineCount - 1
        if (line < 0 || result.getLineStart(line) == result.getLineEnd(line, visibleEnd = true)) return@drawWithContent
        val left = result.getLineLeft(line)
        val right = result.getLineRight(line)
        val width = right - left
        if (width <= 0f) return@drawWithContent

        val halfBand = width * 0.25f
        val center = left - halfBand + (width + halfBand * 2) * phase.value
        if (center + halfBand <= left || center - halfBand >= right) return@drawWithContent
        val highlight = if (foreground.luminance() > 0.5f) Color.Black else Color.White
        clipRect(left, result.getLineTop(line), right, result.getLineBottom(line)) {
            drawText(result, Brush.horizontalGradient(
                colors = listOf(Color.Transparent, highlight.copy(alpha = 0.25f), Color.Transparent),
                startX = center - halfBand,
                endX = center + halfBand,
            ))
        }
    }
}
