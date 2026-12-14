// Adapted from T3 Code (https://github.com/pingdotgg/t3code) at ef54fc1:
//   apps/mobile-nitro/Modules/T3Markdown/android/src/main/java/com/margelo/nitro/app/t3markdown/MarkdownBlocks.kt
//     (CodeBlockView and CopyButtonView: the code block's header, divider and copy button)
//   apps/mobile/src/native/CodeBlockFrame.tsx (the header's sizes)
//   apps/mobile/src/native/EnrichedMarkdownText.tsx (the Markdown sizes and spacing)
//   apps/mobile/src/lib/copyTextWithHaptic.ts (a copy gives a light haptic)
// MIT License, Copyright (c) 2026 T3 Tools Inc. See THIRD_PARTY_NOTICES.
package dev.burooj.cockpitradio.ui.markdown

import android.content.ClipData
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.burooj.cockpitradio.ui.LocalRadioColors
import dev.burooj.cockpitradio.ui.markdown.MarkdownParser.Block
import dev.burooj.cockpitradio.ui.markdown.MarkdownParser.Span
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A bot's Markdown, at T3 Code's sizes: body 16/23, headings 21, 19, 17 and 15. [streaming] adds the caret at the end. Each
 * block is its own composable, keyed by position, so while a reply streams only its last block
 * recomposes and the ones above it stay where they are.
 */
@Composable
fun Markdown(text: String, modifier: Modifier = Modifier, streaming: Boolean = false, color: Color = MaterialTheme.colorScheme.onSurface) {
    // While it streams, half-written Markdown is held steady (T-269 wave 2) so no marker shows and then vanishes.
    val steady = remember(text, streaming) { if (streaming) StreamingMarkdown.steady(text) else text }
    val blocks = rememberBlocks(steady)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        blocks.forEachIndexed { index, block ->
            val caret = streaming && index == blocks.lastIndex
            androidx.compose.runtime.key(index) { MarkdownBlock(block, caret, color, first = index == 0) }
        }
        // Blocks that end in text carry the caret themselves; after the others it goes on its own line.
        if (streaming && blocks.lastOrNull().let { it == null || it is Block.Code || it is Block.Table || it is Block.Rule }) {
            Text(caretText(), style = bodyStyle())
        }
    }
}

/**
 * Where long replies are parsed: off the main thread, so a long reply can't hold up drawing (T-222
 * review). Tests provide their own dispatcher, to see the screen wait for it.
 */
val LocalMarkdownDispatcher = staticCompositionLocalOf<CoroutineDispatcher> { Dispatchers.Default }

/** Text up to this long is parsed where it is drawn: that takes well under a millisecond. */
internal const val PARSE_IN_PLACE_LIMIT = 4_000

/**
 * [text]'s blocks. A long text is parsed on [LocalMarkdownDispatcher]; while that runs it shows its
 * previous blocks (a streaming reply's last parse), or before the first parse, its plain text.
 */
@Composable
private fun rememberBlocks(text: String): List<Block> {
    val inPlace = text.length <= PARSE_IN_PLACE_LIMIT
    val now = remember(text, inPlace) { if (inPlace) MarkdownParser.parse(text) else null }
    var parsed by remember { mutableStateOf<List<Block>?>(null) }
    // The in-place parse is kept too, so a reply that grows past the limit goes on showing its
    // blocks, not its raw text, until the long parse is ready (T-222 review).
    if (now != null) SideEffect { parsed = now }
    val dispatcher = LocalMarkdownDispatcher.current
    LaunchedEffect(text, inPlace, dispatcher) {
        if (!inPlace) parsed = withContext(dispatcher) { MarkdownParser.parse(text) }
    }
    return now ?: parsed ?: listOf(Block.Paragraph(listOf(Span(text))))
}

@Composable
private fun caretText(): AnnotatedString = buildAnnotatedString {
    withStyle(SpanStyle(color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Black)) { append(CARET) }
}

/** The caret at the end of a reply that is still streaming. */
const val STREAMING_CARET = "▍"

private const val CARET = STREAMING_CARET

/** T3 Code's body: 16/23. */
@Composable
private fun bodyStyle(): TextStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp, lineHeight = 23.sp)

/** T3 Code's heading sizes, level 1 to 4 and beyond; each line is 1.35 times its size. */
private val HEADING_SIZES = listOf(21, 19, 17, 15)

/** Blocks, tables and code: T3 Code's radius and a hairline border. */
private val BLOCK_SHAPE = RoundedCornerShape(8.dp)

/** One physical pixel, T3 Code's hairline. */
@Composable
private fun hairline(): Dp = with(LocalDensity.current) { 1.toDp() }

@Composable
private fun MarkdownBlock(block: Block, caret: Boolean, color: Color, first: Boolean) {
    val body = bodyStyle()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    when (block) {
        is Block.Heading -> {
            val size = HEADING_SIZES[(block.level - 1).coerceIn(0, HEADING_SIZES.lastIndex)]
            Text(
                inlineText(block.text, caret),
                // 8 dp above a heading, on top of the gap between blocks, unless it opens the reply.
                Modifier.padding(top = if (first) 0.dp else 8.dp),
                style = body.copy(fontSize = size.sp, lineHeight = (size * 1.35f).sp, fontWeight = FontWeight.Bold),
                color = color,
            )
        }
        is Block.Paragraph -> Text(inlineText(block.text, caret), style = body, color = color)
        is Block.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
            Box(Modifier.width(2.dp).fillMaxHeight().background(MaterialTheme.colorScheme.outlineVariant))
            Text(inlineText(block.text, caret), Modifier.padding(start = 12.dp), style = body, color = muted)
        }
        is Block.ListBlock -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            block.items.forEachIndexed { i, item ->
                Row {
                    Text(if (block.ordered) "${block.start + i}." else "•", Modifier.width(22.dp), style = body, color = muted)
                    Text(inlineText(item, caret && i == block.items.lastIndex), style = body, color = color)
                }
            }
        }
        is Block.Rule -> HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        is Block.Code -> CodeBlock(block)
        is Block.Table -> MarkdownTable(block, color)
    }
}

/** How long the copy button shows its check after a copy, as T3 Code's does. */
internal const val COPIED_MS = 1_200L

/**
 * A fenced code block, as T3 Code draws it: a panel in the palette's own colours with a hairline border, a
 * header with the language and a copy button over a faint divider, and the code below, scrolling sideways
 * instead of wrapping.
 */
@Composable
private fun CodeBlock(block: Block.Code) {
    val colors = LocalRadioColors.current
    val highlighted = remember(block.code, colors) { highlight(block.code, colors.codeText, colors.codeKeyword, colors.codeString, colors.codeComment) }
    // The copy button lies over the block's top-right corner, as in T3 Code: a 48 dp square whose glyph sits
    // in the 32 dp header and whose lower part reaches over the code's top padding.
    Box(Modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth()
                .background(colors.codeBackground, BLOCK_SHAPE)
                .border(hairline(), MaterialTheme.colorScheme.outlineVariant, BLOCK_SHAPE),
        ) {
            Row(Modifier.fillMaxWidth().heightIn(min = HEADER_HEIGHT), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    block.language,
                    Modifier.weight(1f).padding(start = 12.dp),
                    style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium, fontFamily = MaterialTheme.typography.labelSmall.fontFamily),
                    color = colors.codeText.copy(alpha = 0.6f),
                    maxLines = 1,
                )
                Spacer(Modifier.width(TOUCH_TARGET))
            }
            HorizontalDivider(thickness = hairline(), color = colors.codeText.copy(alpha = 0.2f))
            Text(
                highlighted,
                modifier = Modifier.horizontalScroll(rememberScrollState()).padding(12.dp),
                style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.5.sp, lineHeight = 20.sp, color = colors.codeText),
                softWrap = false,
            )
        }
        CopyButton(block.code, colors.codeText.copy(alpha = 0.6f), Modifier.align(Alignment.TopEnd))
    }
}

/** The code block's header height, and the copy button's square touch target. */
private val HEADER_HEIGHT = 32.dp
private val TOUCH_TARGET = 48.dp

/**
 * The code block's copy button: two sheets, or a check for [COPIED_MS] after the latest copy. A copy puts
 * [code] on the clipboard with a light haptic. Its touch target is a full 48 dp square; the glyph is centred
 * in the header's top 32 dp of it.
 */
@Composable
private fun CopyButton(code: String, tint: Color, modifier: Modifier) {
    val clipboard = LocalClipboard.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var copied by remember(code) { mutableStateOf(false) }
    // Keyed on each tap, so a second copy restarts the check's time.
    var taps by remember(code) { mutableIntStateOf(0) }
    LaunchedEffect(taps) {
        if (taps > 0) {
            delay(COPIED_MS)
            copied = false
        }
    }
    Box(
        modifier.size(TOUCH_TARGET)
            .semantics { contentDescription = if (copied) "Copied" else "Copy code" }
            .clickable(role = Role.Button) {
                haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
                scope.launch { clipboard.setClipEntry(ClipData.newPlainText("code", code).toClipEntry()) }
                copied = true
                taps++
            },
        contentAlignment = Alignment.TopCenter,
    ) {
        Box(Modifier.size(TOUCH_TARGET, HEADER_HEIGHT), contentAlignment = Alignment.Center) {
            CopyIcon(copied, tint, Modifier.size(14.dp))
        }
    }
}

/** T3 Code's copy glyph on a 24-unit grid: the front sheet whole and the back one where it shows, or a check. */
@Composable
private fun CopyIcon(copied: Boolean, tint: Color, modifier: Modifier) {
    Canvas(modifier) {
        val unit = size.minDimension / 24f
        val stroke = Stroke(width = size.minDimension / 14f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val path = androidx.compose.ui.graphics.Path()
        if (copied) {
            path.moveTo(4f * unit, 12.5f * unit)
            path.lineTo(9.5f * unit, 18f * unit)
            path.lineTo(20f * unit, 6.5f * unit)
            drawPath(path, tint, style = stroke)
        } else {
            drawRoundRect(tint, Offset(9f * unit, 8f * unit), Size(11f * unit, 13f * unit), CornerRadius(2f * unit), style = stroke)
            path.moveTo(15f * unit, 3f * unit)
            path.lineTo(6f * unit, 3f * unit)
            path.quadraticTo(4f * unit, 3f * unit, 4f * unit, 5f * unit)
            path.lineTo(4f * unit, 16f * unit)
            drawPath(path, tint, style = stroke)
        }
    }
}

@Composable
private fun MarkdownTable(table: Block.Table, color: Color) {
    val scheme = MaterialTheme.colorScheme
    val columns = maxOf(table.header.size, table.rows.maxOfOrNull { it.size } ?: 0)
    Column(
        Modifier.fillMaxWidth()
            .clip(BLOCK_SHAPE)
            .border(hairline(), scheme.outlineVariant, BLOCK_SHAPE),
    ) {
        TableRow(table.header, columns, header = true, color = color)
        table.rows.forEach { row ->
            HorizontalDivider(thickness = hairline(), color = scheme.outlineVariant)
            TableRow(row, columns, header = false, color = color)
        }
    }
}

@Composable
private fun TableRow(cells: List<List<Span>>, columns: Int, header: Boolean, color: Color) {
    Row(
        Modifier.fillMaxWidth()
            // The header sits on the code block's panel colour, as in T3 Code.
            .then(if (header) Modifier.background(LocalRadioColors.current.codeBackground) else Modifier)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        for (c in 0 until columns) {
            Text(
                inlineText(cells.getOrNull(c).orEmpty(), caret = false),
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (header) FontWeight.Bold else null,
                color = color,
            )
        }
    }
}

@Composable
private fun inlineText(spans: List<Span>, caret: Boolean): AnnotatedString {
    val scheme = MaterialTheme.colorScheme
    return buildAnnotatedString {
        for (span in spans) {
            val url = span.link?.let(::openableLink)
            // T3 Code's inline styles: code in monospace at 0.9 of the size, muted, with no background;
            // links in the accent colour, not underlined.
            val style = SpanStyle(
                fontWeight = if (span.bold) FontWeight.Bold else null,
                fontStyle = if (span.italic) FontStyle.Italic else null,
                textDecoration = if (span.strike) TextDecoration.LineThrough else null,
                fontFamily = if (span.code) FontFamily.Monospace else null,
                fontSize = if (span.code) 0.9.em else androidx.compose.ui.unit.TextUnit.Unspecified,
                color = when {
                    url != null -> scheme.primary
                    span.code -> scheme.onSurfaceVariant
                    else -> Color.Unspecified
                },
            )
            if (url == null) {
                withStyle(style) { append(span.text) }
                continue
            }
            // A tap opens it; after it, where it goes, so a link can't hide its target behind its words.
            withLink(LinkAnnotation.Url(url, TextLinkStyles(style))) { append(span.text) }
            val target = linkTarget(url)
            if (!span.text.trim().equals(target, ignoreCase = true) && span.text.trim() != url) {
                withStyle(SpanStyle(color = scheme.onSurfaceVariant)) { append(" ($target)") }
            }
        }
        if (caret) withStyle(SpanStyle(color = scheme.primary, fontWeight = FontWeight.Black)) { append(CARET) }
    }
}

private val OPENABLE_SCHEMES = setOf("http", "https", "mailto")

/** The address a link may open: web and mail addresses only. Any other (`javascript:`, `intent:`, a file) stays text. */
internal fun openableLink(target: String): String? {
    val url = target.trim()
    val scheme = url.substringBefore(':', missingDelimiterValue = "").lowercase()
    return url.takeIf { scheme in OPENABLE_SCHEMES && url.length > scheme.length + 1 }
}

/** Where a link goes, as shown beside it: a web address's host, or a mail address. */
internal fun linkTarget(url: String): String =
    if (url.startsWith("mailto:", ignoreCase = true)) url.substring("mailto:".length).substringBefore('?')
    else runCatching { java.net.URI(url).host }.getOrNull() ?: url

private val KEYWORDS = setOf(
    "fun", "val", "var", "if", "else", "for", "while", "return", "class", "def", "import", "from", "true", "false",
    "null", "None", "True", "False", "let", "const", "function", "async", "await", "in", "of", "new", "export",
    "sudo", "cd", "echo", "rm", "mkdir", "touch",
)

/** A small, language-blind highlighter: strings, comments, keywords and numbers. */
internal fun highlight(code: String, text: Color, keyword: Color, string: Color, comment: Color): AnnotatedString = buildAnnotatedString {
    var i = 0
    while (i < code.length) {
        val c = code[i]
        when {
            c == '"' || c == '\'' -> {
                var j = i + 1
                while (j < code.length && code[j] != c && code[j] != '\n') j += if (code[j] == '\\') 2 else 1
                val end = minOf(j + 1, code.length)
                withStyle(SpanStyle(color = string)) { append(code.substring(i, end)) }
                i = end
            }
            code.startsWith("//", i) || (c == '#' && (i == 0 || code[i - 1].isWhitespace())) -> {
                val end = code.indexOf('\n', i).let { if (it < 0) code.length else it }
                withStyle(SpanStyle(color = comment)) { append(code.substring(i, end)) }
                i = end
            }
            c.isLetter() || c == '_' -> {
                var j = i
                while (j < code.length && (code[j].isLetterOrDigit() || code[j] == '_')) j++
                val word = code.substring(i, j)
                if (word in KEYWORDS) withStyle(SpanStyle(color = keyword)) { append(word) } else withStyle(SpanStyle(color = text)) { append(word) }
                i = j
            }
            else -> {
                // Everything up to the next string, comment or word, as one span.
                var j = i + 1
                while (j < code.length && code[j] !in "\"'/#" && !code[j].isLetter() && code[j] != '_') j++
                withStyle(SpanStyle(color = text)) { append(code.substring(i, j)) }
                i = j
            }
        }
    }
}
