package com.jackcaow.smoothmarkdown

import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.jackcaow.smoothmarkdown.ast.Node
import com.jackcaow.smoothmarkdown.ast.Paragraph
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class StreamingMarkdownBackgroundUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun nativeWorkIsOffMainAndCompletionFollowsFinalCompositionOnlyOnce() {
        val source = "Hello **world** 中文🙂"
        val flow = flowOf("Hello ", "**world** 中文🙂")
        val html = mutableStateOf(false)
        val completions = mutableListOf<String>()
        val errors = mutableListOf<Throwable>()
        var composedSource: String? = null
        var parserThread: Long? = null
        val registry = MarkdownBuilderRegistry().register(Paragraph::class, object : MarkdownNodeBuilder {
            override fun canBuild(node: Node) = node is Paragraph
            @Composable override fun Render(node: Node, context: MarkdownBuilderContext) {
                val document = LocalStreamingMarkdownDocument.current
                context.renderInlineChildren(node)
                SideEffect {
                    composedSource = document?.source
                    if (document?.parserThreadId != null) parserThread = document.parserThreadId
                }
            }
        })
        val bridge = Class.forName("com.jackcaow.smoothmarkdown.nativeparser.RustMarkdownBridge")
        val count = bridge.getDeclaredField("successfulParses").apply { isAccessible = true }.get(null) as AtomicLong
        val before = count.get()
        compose.setContent { MaterialTheme {
            StreamMarkdown(flow, throttleMillis = 1_000, builderRegistry = registry, enableHtml = html.value,
                onError = { errors += it },
                onComplete = {
                    assertSame(Looper.getMainLooper(), Looper.myLooper())
                    assertEquals("Final document must already have participated in UI composition", source, composedSource)
                    completions += it
                })
        } }
        compose.waitUntil(5_000) { completions.size == 1 || errors.isNotEmpty() }
        compose.runOnIdle { assertTrue("Callback error: ${errors.joinToString { it.stackTraceToString() }}", errors.isEmpty()) }
        compose.onNodeWithText("Hello world 中文🙂", substring = true).assertExists()
        compose.runOnIdle {
            assertTrue("The real packaged JNI parser must run", count.get() > before)
            assertNotNull(parserThread)
            assertNotEquals("Native parse and wire decode belong to the worker", Thread.currentThread().id, parserThread)
            assertEquals(listOf(source), completions)
            html.value = true
        }
        compose.waitForIdle()
        compose.runOnIdle { html.value = false }
        compose.waitUntil(5_000) { composedSource == source }
        compose.runOnIdle { assertEquals("Configuration changes must not repeat completion", listOf(source), completions) }
    }

    @Test fun customParserCallbacksAndCompletionStayOnMainThread() {
        var invocations = 0
        val plugins = ParserPluginRegistry().apply { register(object : InlineParserPlugin {
            override val id = "main-only"
            override val name = "Main only"
            override val triggerCharacter = '@'
            override fun canParse(text: String, index: Int) = text[index] == '@'
            override fun parse(text: String, startIndex: Int): InlineParseResult {
                assertSame("Opaque plugin callbacks retain their UI-thread contract", Looper.getMainLooper(), Looper.myLooper())
                invocations++
                return InlineParseResult(PluginInlineNode(), text.length - startIndex)
            }
            override fun render(node: PluginInlineNode) = InlinePluginPresentation("UI-only")
        }) }
        val source = flowOf("@custom")
        val completions = mutableListOf<String>()
        compose.setContent { MaterialTheme {
            StreamMarkdown(source, plugins = plugins, throttleMillis = 0, onComplete = {
                assertSame(Looper.getMainLooper(), Looper.myLooper())
                assertTrue(invocations > 0)
                completions += it
            })
        } }
        compose.waitUntil(5_000) { completions.size == 1 }
        compose.onNodeWithText("UI-only").assertExists()
        compose.runOnIdle { assertEquals(listOf("@custom"), completions) }
    }

    @Test fun replacingAnUnfinishedFlowCannotCompleteOrRestoreItsOldDocument() {
        val unfinished: Flow<String> = flow { emit("Old source"); awaitCancellation() }
        val current = mutableStateOf(unfinished)
        val completions = mutableListOf<String>()
        compose.setContent { MaterialTheme {
            StreamMarkdown(current.value, throttleMillis = 0, onComplete = { completions += it })
        } }
        compose.waitUntil(5_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasText("Old source")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.runOnIdle { current.value = flowOf("New final") }
        compose.waitUntil(5_000) { completions.size == 1 }
        compose.onNodeWithText("New final").assertExists()
        compose.onNodeWithText("Old source").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("New final"), completions) }
    }

    @Test fun shimmerDrawsOnlyTheLastWrappedLineAndStopsAtCompletion() {
        val source = "Existing paragraph\n\nThe flowing output wraps across multiple lines."
        val paragraph = "The flowing output wraps across multiple lines."
        val end = CompletableDeferred<Unit>()
        val chunks = flow { emit(source); end.await() }
        val completed = mutableListOf<String>()
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(190.dp).background(Color.White)) {
                    MarkdownStreamingTailShimmer {
                        StreamMarkdown(chunks, throttleMillis = 0, scrollable = false,
                            styleSheet = MarkdownStyleSheet(textColor = Color.Black), onComplete = { completed += it })
                    }
                }
            }
        }
        compose.waitUntil(5_000) {
            compose.mainClock.advanceTimeByFrame()
            compose.onAllNodes(hasText(paragraph)).fetchSemanticsNodes().isNotEmpty()
        }
        val first = compose.onNodeWithText("Existing paragraph")
        val tail = compose.onNodeWithText(paragraph)
        val layouts = mutableListOf<TextLayoutResult>()
        tail.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        val layout = layouts.single()
        assertTrue("Exercise real wrapping inside the same paragraph", layout.lineCount > 1)
        val lastTop = layout.getLineTop(layout.lineCount - 1).toInt()
        val beforeFirst = first.captureToImage().toPixelMap()
        val beforeTail = tail.captureToImage().toPixelMap()
        compose.mainClock.advanceTimeBy(680)
        val afterFirst = first.captureToImage().toPixelMap()
        val afterTail = tail.captureToImage().toPixelMap()
        for (y in 0 until beforeFirst.height) for (x in 0 until beforeFirst.width) {
            assertEquals("Sealed paragraph changed", beforeFirst[x, y], afterFirst[x, y])
        }
        var lastLineChanged = false
        for (y in 0 until beforeTail.height) for (x in 0 until beforeTail.width) {
            if (y < lastTop) assertEquals("Earlier visual line changed", beforeTail[x, y], afterTail[x, y])
            else if (beforeTail[x, y] != afterTail[x, y]) lastLineChanged = true
        }
        assertTrue("No change was visible in the newest line", lastLineChanged)
        end.complete(Unit)
        compose.waitUntil(5_000) {
            compose.mainClock.advanceTimeByFrame()
            completed == listOf(source)
        }
        val finalTail = tail.captureToImage().toPixelMap()
        compose.mainClock.advanceTimeBy(680)
        val laterTail = tail.captureToImage().toPixelMap()
        for (y in 0 until finalTail.height) for (x in 0 until finalTail.width) {
            assertEquals("Completed paragraph kept animating", finalTail[x, y], laterTail[x, y])
        }
    }
}
