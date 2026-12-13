package dev.burooj.cockpitradio.ui.markdown

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.burooj.cockpitradio.ui.LocalRadioColors
import dev.burooj.cockpitradio.ui.markdown.MarkdownParser.Block
import dev.burooj.cockpitradio.ui.markdown.MarkdownParser.Span
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A bot's Markdown, drawn with Material 3's type scale. [streaming] adds the caret at the end. Each
 * block is its own composable, keyed by position, so while a reply streams only its last block
 * recomposes and the ones above it stay where they are.
 */
@Composable
fun Markdown(text: String, modifier: Modifier = Modifier, streaming: Boolean = false, color: Color = MaterialTheme.colorScheme.onSurface) {
    val blocks = rememberBlocks(text)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        blocks.forEachIndexed { index, block ->
            val caret = streaming && index == blocks.lastIndex
            androidx.compose.runtime.key(index) { MarkdownBlock(block, caret, color) }
        }
        // Blocks that end in text carry the caret themselves; after the others it goes on its own line.
        if (streaming && blocks.lastOrNull().let { it == null || it is Block.Code || it is Block.Table || it is Block.Rule }) {
            Text(caretText(), style = MaterialTheme.typography.bodyLarge)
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

@Composable
private fun MarkdownBlock(block: Block, caret: Boolean, color: Color) {
    val type = MaterialTheme.typography
    when (block) {
        is Block.Heading -> Text(
            inlineText(block.text, caret),
            style = when (block.level) {
                1 -> type.titleLarge
                2 -> type.titleMedium
                else -> type.titleSmall
            }.copy(fontWeight = FontWeight.Bold),
            color = color,
        )
        is Block.Paragraph -> Text(inlineText(block.text, caret), style = type.bodyLarge, color = color)
        is Block.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(MaterialTheme.colorScheme.primary, RoundedCornerShape(2.dp)))
            Text(inlineText(block.text, caret), Modifier.padding(start = 10.dp), style = type.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        is Block.ListBlock -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            block.items.forEachIndexed { i, item ->
                Row {
                    Text(if (block.ordered) "${block.start + i}." else "•", Modifier.width(22.dp), style = type.bodyLarge,
                        color = MaterialTheme.colorScheme.primary)
                    Text(inlineText(item, caret && i == block.items.lastIndex), style = type.bodyLarge, color = color)
                }
            }
        }
        is Block.Rule -> HorizontalDivider(color = MaterialTheme.colorScheme.outline)
        is Block.Code -> CodeBlock(block)
        is Block.Table -> MarkdownTable(block, color)
    }
}

/** Expressive Pulse's code block: a dark panel in both palettes, monospace, scrolling sideways. */
@Composable
private fun CodeBlock(block: Block.Code) {
    val colors = LocalRadioColors.current
    val highlighted = remember(block.code, colors) { highlight(block.code, colors.codeText, colors.codeKeyword, colors.codeString, colors.codeComment) }
    Column(
        Modifier.fillMaxWidth()
            .background(colors.codeBackground, RoundedCornerShape(16.dp))
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        if (block.language.isNotBlank()) {
            Text(block.language, style = MaterialTheme.typography.labelSmall, color = colors.codeComment)
        }
        Text(
            highlighted,
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 19.sp, color = colors.codeText),
            softWrap = false,
        )
    }
}

@Composable
private fun MarkdownTable(table: Block.Table, color: Color) {
    val scheme = MaterialTheme.colorScheme
    val columns = maxOf(table.header.size, table.rows.maxOfOrNull { it.size } ?: 0)
    Column(
        Modifier.fillMaxWidth()
            .border(1.dp, scheme.outlineVariant, RoundedCornerShape(14.dp))
            .background(scheme.surfaceContainerLowest, RoundedCornerShape(14.dp)),
    ) {
        TableRow(table.header, columns, header = true, color = color)
        table.rows.forEach { row ->
            HorizontalDivider(color = scheme.outlineVariant)
            TableRow(row, columns, header = false, color = color)
        }
    }
}

@Composable
private fun TableRow(cells: List<List<Span>>, columns: Int, header: Boolean, color: Color) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth()
            .then(if (header) Modifier.background(scheme.surfaceContainer, RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp)) else Modifier)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        for (c in 0 until columns) {
            Text(
                inlineText(cells.getOrNull(c).orEmpty(), caret = false),
                Modifier.weight(1f),
                style = if (header) MaterialTheme.typography.labelLarge else MaterialTheme.typography.bodyMedium,
                fontWeight = if (header || c == 0) FontWeight.SemiBold else null,
                color = if (header) scheme.onSurfaceVariant else color,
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
            val style = SpanStyle(
                fontWeight = if (span.bold) FontWeight.Bold else null,
                fontStyle = if (span.italic) FontStyle.Italic else null,
                textDecoration = when {
                    span.strike -> TextDecoration.LineThrough
                    url != null -> TextDecoration.Underline
                    else -> null
                },
                fontFamily = if (span.code) FontFamily.Monospace else null,
                background = if (span.code) scheme.surfaceContainerHigh else Color.Unspecified,
                color = if (url != null || span.code) scheme.primary else Color.Unspecified,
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
