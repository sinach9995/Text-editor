package com.asoraksh.hermeseditor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.ClickableText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Read-only previews for Word, Excel, PDF and pictures.
 *
 * Each composable draws what the document *looks like* — a crisp page bitmap
 * for a PDF, selectable lazy paragraphs and scrollable rich tables for Word, a
 * two-way scrollable grid for Excel, and a zoomable picture viewer — instead of
 * dumping extracted text into the editor.
 */
object DocumentViews {

    // --- Word --------------------------------------------------------------

    @Composable
    fun WordBody(blocks: List<DocumentText.Block>, modifier: Modifier = Modifier) {
        val style = LocalDocumentViewStyle.current
        val scale = if (style.fontSize.isFinite() && style.fontSize > 0f) (style.fontSize / 17f).coerceIn(0.75f, 1.8f) else 1f
        val listState = rememberLazyListState(
            initialFirstVisibleItemIndex = style.initialScroll.coerceIn(0, (blocks.size - 1).coerceAtLeast(0))
        )
        LaunchedEffect(listState.firstVisibleItemIndex) {
            style.onScrollChanged(listState.firstVisibleItemIndex)
        }
        SelectionContainer {
            LazyColumn(
                state = listState,
                modifier = modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = style.pinchScale
                        scaleY = style.pinchScale
                        transformOrigin = TransformOrigin(0.5f, 0.5f)
                    },
                contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 14.dp, bottom = 76.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(blocks) { _, block ->
                    when (block) {
                        is DocumentText.Block.Paragraph -> WordParagraph(block, scale, style.docRtl, style.onLinkClick)
                        is DocumentText.Block.Table -> WordTable(block, scale, style.docRtl, style.onLinkClick)
                        DocumentText.Block.Divider -> HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun wordAnnotated(
        spans: List<DocumentText.Span>,
        baseSizeSp: Float,
        scale: Float,
        defaultColor: Color,
    ): AnnotatedString {
        val linkColor = MaterialTheme.colorScheme.primary
        val codeBg = MaterialTheme.colorScheme.surfaceVariant
        return buildAnnotatedString {
            for (span in spans) {
                val start = length
                val decorations = buildList {
                    if (span.underline || span.url != null) add(TextDecoration.Underline)
                    if (span.strike) add(TextDecoration.LineThrough)
                }
                val combinedDecoration = when (decorations.size) {
                    0 -> null
                    1 -> decorations[0]
                    else -> TextDecoration.combine(decorations)
                }
                val spanSize = if (span.sizePt > 0f) (span.sizePt * scale).coerceIn(10f, 44f).sp else baseSizeSp.sp
                withStyle(
                    SpanStyle(
                        fontWeight = if (span.bold) FontWeight.Bold else null,
                        fontStyle = if (span.italic) FontStyle.Italic else null,
                        fontFamily = if (span.mono) FontFamily.Monospace else null,
                        background = if (span.mono) codeBg else Color.Unspecified,
                        textDecoration = combinedDecoration,
                        fontSize = spanSize,
                        color = if (span.url != null) linkColor else defaultColor,
                    )
                ) { append(span.text) }
                if (span.url != null) {
                    addStringAnnotation("doc-url", span.url, start, length)
                }
            }
        }
    }

    @Composable
    private fun WordParagraph(
        block: DocumentText.Block.Paragraph,
        scale: Float,
        fallbackRtl: Boolean,
        onLinkClick: (String) -> Unit,
    ) {
        val colors = MaterialTheme.colorScheme
        val isRtl = block.rtl || fallbackRtl
        val baseSizeSp = when (block.style) {
            DocumentText.ParagraphStyle.TITLE -> 24f
            DocumentText.ParagraphStyle.HEADING -> 19f
            DocumentText.ParagraphStyle.SUBHEADING -> 16f
            DocumentText.ParagraphStyle.QUOTE -> 14.5f
            DocumentText.ParagraphStyle.BODY -> 15f
        } * scale
        val align = when (block.align) {
            DocumentText.Align.CENTER -> TextAlign.Center
            DocumentText.Align.END -> TextAlign.End
            DocumentText.Align.START -> TextAlign.Start
        }
        val textColor = if (block.style == DocumentText.ParagraphStyle.QUOTE) colors.onSurfaceVariant else colors.onBackground
        val largestRun = (block.spans.maxOfOrNull { it.sizePt } ?: 0f) * scale
        val annotated = wordAnnotated(block.spans, baseSizeSp, scale, textColor)
        val hasLinks = block.spans.any { it.url != null }
        val marker = block.listMarker ?: if (block.bullet) "•" else null
        val textStyle = TextStyle(
            fontSize = baseSizeSp.sp,
            lineHeight = (maxOf(baseSizeSp, largestRun) * 1.48f).sp,
            textAlign = align,
            color = textColor,
            textDirection = if (isRtl) TextDirection.Rtl else TextDirection.Ltr,
        )

        val content: @Composable (Modifier) -> Unit = { mod ->
            if (hasLinks) {
                ClickableText(
                    text = annotated,
                    style = textStyle,
                    modifier = mod,
                    onClick = { offset ->
                        annotated.getStringAnnotations("doc-url", offset, offset)
                            .firstOrNull()?.let { onLinkClick(it.item) }
                    },
                )
            } else {
                Text(text = annotated, style = textStyle, modifier = mod)
            }
        }

        val indent = (block.listLevel.coerceIn(0, 6) * 16).dp
        CompositionLocalProvider(LocalLayoutDirection provides if (isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
            if (block.style == DocumentText.ParagraphStyle.QUOTE) {
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(start = indent, top = 2.dp, bottom = 2.dp)) {
                    Box(
                        Modifier
                            .width(3.dp)
                            .fillMaxHeight()
                            .background(colors.primary.copy(alpha = 0.7f), RoundedCornerShape(2.dp))
                    )
                    Spacer(Modifier.width(10.dp))
                    content(Modifier.weight(1f))
                }
            } else if (marker != null) {
                Row(Modifier.fillMaxWidth().padding(start = indent)) {
                    Text(
                        text = marker,
                        fontSize = baseSizeSp.sp,
                        fontWeight = if (marker != "•") FontWeight.Medium else FontWeight.Bold,
                        color = colors.primary,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                    content(Modifier.weight(1f))
                }
            } else {
                content(Modifier.fillMaxWidth().padding(start = indent))
            }
        }
    }

    @Composable
    private fun WordTable(
        block: DocumentText.Block.Table,
        scale: Float,
        fallbackRtl: Boolean,
        onLinkClick: (String) -> Unit,
    ) {
        val colors = MaterialTheme.colorScheme
        val colCount = block.rows.maxOfOrNull { it.size } ?: 0
        if (colCount == 0) return
        val borderColor = colors.outlineVariant
        val minColWidth = if (colCount <= 3) 120.dp else 112.dp
        BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            val isScrollable = colCount >= 4 || minColWidth * colCount > maxWidth
            val naturalColWidth = if (!isScrollable) {
                (maxWidth - 2.dp) / colCount
            } else minColWidth
            val totalWidth = (naturalColWidth * colCount).coerceAtLeast(maxWidth)
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = colors.surface,
                border = BorderStroke(1.dp, borderColor),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    Modifier
                        .then(if (isScrollable) Modifier.horizontalScroll(rememberScrollState()) else Modifier)
                        .width(if (isScrollable) totalWidth else maxWidth)
                ) {
                    for ((rowIndex, row) in block.rows.withIndex()) {
                        val isHeader = rowIndex < block.headerRows
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .background(if (isHeader) colors.surfaceVariant else colors.surface),
                        ) {
                            for (colIndex in 0 until colCount) {
                                val cellSpans = row.getOrNull(colIndex) ?: emptyList()
                                val annotated = wordAnnotated(
                                    cellSpans,
                                    13.5f * scale,
                                    scale,
                                    if (isHeader) colors.onBackground else colors.onSurfaceVariant,
                                )
                                val cellHasLinks = cellSpans.any { it.url != null }
                                val cellStyle = TextStyle(
                                    fontSize = (13.5f * scale).sp,
                                    lineHeight = (19f * scale).sp,
                                    fontWeight = if (isHeader) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (isHeader) colors.onBackground else colors.onSurfaceVariant,
                                    textDirection = if (fallbackRtl) TextDirection.Rtl else TextDirection.Content,
                                )
                                val cellMod = (if (isScrollable) Modifier.width(naturalColWidth) else Modifier.weight(1f))
                                    .border(0.5.dp, borderColor.copy(alpha = 0.6f))
                                    .padding(horizontal = 10.dp, vertical = 7.dp)
                                if (cellHasLinks) {
                                    ClickableText(
                                        text = annotated,
                                        style = cellStyle,
                                        modifier = cellMod,
                                        onClick = { offset ->
                                            annotated.getStringAnnotations("doc-url", offset, offset)
                                                .firstOrNull()?.let { onLinkClick(it.item) }
                                        },
                                    )
                                } else {
                                    Text(text = annotated, style = cellStyle, modifier = cellMod)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // --- Excel -------------------------------------------------------------

    /**
     * The grid is lazy in rows: a 5,000-row sheet would otherwise compose tens
     * of thousands of Text nodes on a single frame and freeze a small phone.
     */
    @Composable
    fun SheetBody(sheet: DocumentText.Sheet, modifier: Modifier = Modifier) {
        val colors = MaterialTheme.colorScheme
        val style = LocalDocumentViewStyle.current
        val listState = rememberLazyListState(
            initialFirstVisibleItemIndex = style.initialScroll.coerceIn(0, (sheet.rows.size - 1).coerceAtLeast(0))
        )
        LaunchedEffect(listState.firstVisibleItemIndex) {
            style.onScrollChanged(listState.firstVisibleItemIndex)
        }
        val gridLine = colors.outlineVariant.copy(alpha = 0.45f)
        LazyColumn(
            state = listState,
            modifier = modifier,
            contentPadding = PaddingValues(bottom = 76.dp),
        ) {
            itemsIndexed(sheet.rows) { index, row ->
                val header = index == 0
                Row(Modifier.fillMaxWidth()) {
                    Box(
                        Modifier
                            .width(ROW_NUMBER_WIDTH)
                            .background(if (header) colors.surfaceVariant else colors.surface)
                            .border(0.5.dp, gridLine)
                            .padding(vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("${index + 1}", fontSize = 9.sp, color = colors.onSurfaceVariant)
                    }
                    for ((column, cell) in row.withIndex()) {
                        Text(
                            text = cell.text,
                            fontSize = 12.sp,
                            maxLines = 3,
                            fontWeight = if (cell.bold || header) FontWeight.SemiBold else FontWeight.Normal,
                            textAlign = if (cell.numeric) TextAlign.End else TextAlign.Start,
                            color = if (header) colors.onBackground else colors.onSurfaceVariant,
                            modifier = Modifier
                                .width(columnWidth(sheet, column))
                                .background(if (header) colors.surfaceVariant else colors.surface)
                                .border(0.5.dp, gridLine)
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }
    }

    /**
     * The widest row decides the grid width. [SheetBody] is given exactly this
     * width so its lazy list can sit inside a horizontal scroll: a lazy list
     * measured with an unbounded width collapses its columns.
     */
    fun gridWidth(sheet: DocumentText.Sheet): Dp {
        val columns = sheet.rows.maxOfOrNull { it.size } ?: 0
        var width = ROW_NUMBER_WIDTH
        for (column in 0 until columns) width += columnWidth(sheet, column)
        return width
    }

    private fun columnWidth(sheet: DocumentText.Sheet, column: Int): Dp {
        val declared = sheet.columnWidths.getOrNull(column)?.takeIf { it > 0f }?.times(7f)?.dp
        return (declared ?: 96.dp).coerceIn(72.dp, 200.dp)
    }

    private val ROW_NUMBER_WIDTH = 34.dp

    // --- PDF ---------------------------------------------------------------

    /**
     * Draws one crisp page sheet at a time, initializing immediately from the
     * bounded page cache so scrolling back up never flashes a spinner.
     */
    @Composable
    fun PdfPage(pages: PdfPages, index: Int, widthPx: Int, modifier: Modifier = Modifier) {
        var bitmap by remember(pages, index, widthPx) { mutableStateOf(pages.cached(index, widthPx)) }
        var failed by remember(pages, index, widthPx) { mutableStateOf(false) }
        LaunchedEffect(pages, index, widthPx) {
            pages.cached(index, widthPx)?.let {
                bitmap = it
                failed = false
                return@LaunchedEffect
            }
            val job = currentCoroutineContext()
            val drawn = withContext(Dispatchers.IO) {
                runCatching {
                    pages.render(index, widthPx) { job.isActive }
                }.getOrNull()
            }
            if (drawn != null) {
                bitmap = drawn
                failed = false
            } else if (job.isActive) {
                failed = true
            }
        }
        val page = bitmap
        Surface(
            modifier = modifier.fillMaxWidth(),
            shape = RoundedCornerShape(4.dp),
            color = Color.White,
            shadowElevation = 2.dp,
            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
        ) {
            when {
                page != null -> Image(
                    bitmap = page.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(page.width.toFloat() / page.height.toFloat()),
                    contentScale = ContentScale.FillWidth,
                )
                failed -> Box(
                    Modifier.fillMaxWidth().padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        stringResource(R.string.err_doc_unsupported),
                        fontSize = 12.sp,
                        color = Color(0xFF4A4E5A),
                    )
                }
                else -> Box(
                    Modifier.fillMaxWidth().aspectRatio(0.707f),
                    contentAlignment = Alignment.Center,
                ) { CircularProgressIndicator() }
            }
        }
    }

    // --- Pictures ----------------------------------------------------------

    @Composable
    fun Picture(uri: String, modifier: Modifier = Modifier) {
        val context = LocalContext.current
        var bitmap by remember(uri) { mutableStateOf<Bitmap?>(null) }
        var failed by remember(uri) { mutableStateOf(false) }
        var zoom by remember(uri) { mutableFloatStateOf(1f) }
        var panX by remember(uri) { mutableFloatStateOf(0f) }
        var panY by remember(uri) { mutableFloatStateOf(0f) }
        LaunchedEffect(uri) {
            val loaded = withContext(Dispatchers.IO) { decode(context, uri) }
            bitmap = loaded
            failed = loaded == null
        }
        val currentZoom by rememberUpdatedState(zoom)
        val currentPanX by rememberUpdatedState(panX)
        val currentPanY by rememberUpdatedState(panY)
        BoxWithConstraints(
            modifier
                .fillMaxSize()
                .clipToBounds()
                .pointerInput(uri) {
                    detectTapGestures(onDoubleTap = {
                        if (currentZoom > 1.05f) {
                            zoom = 1f; panX = 0f; panY = 0f
                        } else {
                            zoom = 2.5f
                        }
                    })
                }
                .pointerInput(uri) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        var multi = false
                        do {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.size >= 2) {
                                multi = true
                                if (pressed.all { it.previousPressed }) {
                                    val z = event.calculateZoom()
                                    val p = event.calculatePan()
                                    val nextZoom = (currentZoom * if (z.isFinite() && z > 0f) z else 1f).coerceIn(1f, 4f)
                                    zoom = nextZoom
                                    if (nextZoom <= 1.01f) {
                                        panX = 0f; panY = 0f
                                    } else {
                                        panX = currentPanX + if (p.x.isFinite()) p.x else 0f
                                        panY = currentPanY + if (p.y.isFinite()) p.y else 0f
                                    }
                                }
                                event.changes.forEach { it.consume() }
                            } else if (multi) {
                                event.changes.forEach { it.consume() }
                            } else if (pressed.size == 1 && currentZoom > 1.01f && pressed[0].previousPressed) {
                                val delta = pressed[0].position - pressed[0].previousPosition
                                panX = currentPanX + delta.x
                                panY = currentPanY + delta.y
                                pressed[0].consume()
                            }
                        } while (event.changes.any { it.pressed })
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            val density = LocalDensity.current
            val maxPanX = (with(density) { maxWidth.toPx() } * (zoom - 1f) / 2f).coerceAtLeast(0f)
            val maxPanY = (with(density) { maxHeight.toPx() } * (zoom - 1f) / 2f).coerceAtLeast(0f)
            val clampedX = panX.coerceIn(-maxPanX, maxPanX)
            val clampedY = panY.coerceIn(-maxPanY, maxPanY)
            val image = bitmap
            when {
                image != null -> Box(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState(), enabled = zoom <= 1.01f)
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        bitmap = image.asImageBitmap(),
                        contentDescription = null,
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(image.width.toFloat() / image.height.toFloat())
                            .graphicsLayer {
                                scaleX = zoom
                                scaleY = zoom
                                translationX = clampedX
                                translationY = clampedY
                            },
                        contentScale = ContentScale.Fit,
                    )
                }
                failed -> Text(
                    stringResource(R.string.err_doc_unsupported),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                else -> CircularProgressIndicator()
            }
        }
    }

    /**
     * Decodes from a private file or a content URI, capped at 2400 px so a 50 MP
     * photograph cannot exhaust the heap. A v1.9.0 tab can still point at a
     * `content://` image, so the resolver is used rather than File(URI).
     */
    private fun decode(context: Context, uri: String): Bitmap? {
        val parsed = runCatching { Uri.parse(uri) }.getOrNull() ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        openStream(context, parsed)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > 2400 || bounds.outHeight / sample > 2400) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return openStream(context, parsed)?.use { BitmapFactory.decodeStream(it, null, options) }
    }

    private fun openStream(context: Context, uri: Uri): java.io.InputStream? = runCatching {
        if (uri.scheme == "file") {
            uri.path?.takeIf { it.isNotBlank() }?.let { File(it).takeIf(File::isFile)?.inputStream() }
        } else {
            context.contentResolver.openInputStream(uri)
        }
    }.getOrNull()
}
