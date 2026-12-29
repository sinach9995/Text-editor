package com.asoraksh.hermeseditor

import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/**
 * Ambient display options for read-only previews so [DocumentViews.WordBody]
 * and [SheetPreview] stay decoupled from signature churn.
 */
internal data class DocumentViewStyle(
    val fontSize: Float = 17f,
    val docRtl: Boolean = false,
    val pinchScale: Float = 1f,
    val pinchCentroid: Offset = Offset.Zero,
    val initialScroll: Int = 0,
    val onScrollChanged: (Int) -> Unit = {},
    val onLinkClick: (String) -> Unit = {},
    val tabKey: String = "",
)

internal val LocalDocumentViewStyle = compositionLocalOf { DocumentViewStyle() }

/**
 * The read-only surface a document tab shows instead of the text editor.
 *
 * A PDF is drawn page by page with pinch-to-zoom, double-tap zoom, and a
 * floating page counter; Word and Excel are laid out lazily from their own
 * structure; and a picture supports pinch/double-tap zoom. Nothing here is
 * editable, and no document is ever turned into an editable text buffer.
 */
@Composable
fun DocumentPreview(
    view: DocumentText.View,
    uri: String,
    modifier: Modifier = Modifier,
    fontSize: Float = 17f,
    docRtl: Boolean = false,
    pinchScale: Float = 1f,
    pinchCentroid: Offset = Offset.Zero,
    initialScroll: Int = 0,
    onScrollChanged: (Int) -> Unit = {},
    onLinkClick: (String) -> Unit = {},
) {
    val file = remember(uri) { runCatching { Uri.parse(uri).path }.getOrNull()?.let(::File) }
    // A picture may still live behind a content:// grant (a tab restored from
    // v1.9.0), so only a document that needs random access to a private file is
    // rejected here.
    if (file == null || (!file.isFile && view != DocumentText.View.IMAGE)) {
        EmptyPreview(null)
        return
    }
    val style = remember(fontSize, docRtl, pinchScale, pinchCentroid, initialScroll, onScrollChanged, onLinkClick, uri) {
        DocumentViewStyle(
            fontSize = fontSize,
            docRtl = docRtl,
            pinchScale = pinchScale,
            pinchCentroid = pinchCentroid,
            initialScroll = initialScroll,
            onScrollChanged = onScrollChanged,
            onLinkClick = onLinkClick,
            tabKey = uri,
        )
    }
    CompositionLocalProvider(LocalDocumentViewStyle provides style) {
        when (view) {
            DocumentText.View.IMAGE ->
                DocumentViews.Picture(uri, modifier.fillMaxSize())
            DocumentText.View.PDF -> PdfPreview(file, modifier)
            DocumentText.View.WORD, DocumentText.View.SHEET -> WordOrSheetPreview(file, uri, modifier)
        }
    }
}

/**
 * Word and Excel are parsed off the frame thread. Keying on [uri] makes
 * switching between two document tabs reload instead of showing the previous
 * document while the new one parses.
 */
@Composable
private fun WordOrSheetPreview(file: File, uri: String, modifier: Modifier = Modifier) {
    var parsed by remember(uri) { mutableStateOf<Result<DocumentText.Content>?>(null) }
    LaunchedEffect(uri) {
        parsed = null
        parsed = withContext(Dispatchers.IO) {
            runCatching { DocumentText.readContent(file, file.name, null) }
        }
    }
    val result = parsed
    when {
        result == null -> Centered { CircularProgressIndicator() }
        result.isFailure -> EmptyPreview(result.exceptionOrNull())
        else -> when (val content = result.getOrThrow()) {
            is DocumentText.Content.Word ->
                Box(modifier.fillMaxSize()) {
                    DocumentViews.WordBody(content.blocks)
                }
            is DocumentText.Content.Book -> SheetPreview(content.sheets, modifier)
        }
    }
}

@Composable
private fun SheetPreview(sheets: List<DocumentText.Sheet>, modifier: Modifier = Modifier) {
    val style = LocalDocumentViewStyle.current
    var selected by rememberSaveable(style.tabKey, sheets.size) { mutableIntStateOf(0) }
    val safeSelected = selected.coerceIn(0, (sheets.size - 1).coerceAtLeast(0))
    val sheet = sheets.getOrNull(safeSelected) ?: sheets.first()
    Column(modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (sheets.size > 1) {
                for ((index, item) in sheets.withIndex()) {
                    FilterChip(
                        selected = index == safeSelected,
                        onClick = { selected = index },
                        label = { Text(item.name, fontSize = 12.sp) },
                        modifier = Modifier.padding(end = 6.dp),
                    )
                }
            } else {
                Text(sheet.name, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            }
            Text(
                pluralStringResource(R.plurals.sheet_rows, sheet.rows.size, sheet.rows.size),
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 6.dp),
            )
        }
        // weight(1f) lets the lazy row grid fill the rest of the screen and
        // scroll smoothly both vertically and horizontally.
        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(MaterialTheme.colorScheme.background)
                .horizontalScroll(rememberScrollState())
        ) {
            DocumentViews.SheetBody(sheet, Modifier.width(DocumentViews.gridWidth(sheet)))
        }
    }
}

@Composable
private fun PdfPreview(file: File, modifier: Modifier = Modifier) {
    val style = LocalDocumentViewStyle.current
    val pages = remember(file.path) { PdfPages(file) }
    var pageCount by remember(file.path) { mutableIntStateOf(0) }
    var failure by remember(file.path) { mutableStateOf<Throwable?>(null) }
    var zoom by rememberSaveable(file.path) { mutableFloatStateOf(1f) }
    var settledZoom by rememberSaveable(file.path) { mutableFloatStateOf(1f) }
    var pinching by remember(file.path) { mutableStateOf(false) }

    // The document is released off the frame thread; PdfPages.close() only
    // marks the tab closed and hands the file handle to a worker.
    DisposableEffect(pages) { onDispose { pages.close() } }
    LaunchedEffect(file.path) {
        val opened = withContext(Dispatchers.IO) { runCatching { pages.prepare() } }
        pageCount = opened.getOrDefault(0)
        failure = opened.exceptionOrNull() ?: if (pageCount == 0) DocumentText.EmptyException() else null
    }
    val problem = failure
    val colors = MaterialTheme.colorScheme
    val backdrop = colors.surfaceVariant.copy(alpha = 0.45f)

    BoxWithConstraints(modifier.fillMaxSize().background(colors.background).clipToBounds()) {
        val density = LocalDensity.current
        val viewportWidthDp = maxWidth
        val viewportWidthPx = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val basePageWidthPx = with(density) { (maxWidth - 12.dp).toPx() }.toInt().coerceAtLeast(320)
        val renderWidthPx = (basePageWidthPx * settledZoom).toInt().coerceIn(320, 4096)

        when {
            problem != null -> EmptyPreview(problem)
            pageCount == 0 -> Centered { CircularProgressIndicator() }
            else -> {
                val initialIndex = style.initialScroll.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
                val listState = rememberLazyListState(initialFirstVisibleItemIndex = initialIndex)
                val horizScroll = rememberScrollState()
                val scope = rememberCoroutineScope()

                val currentPage by remember(pageCount) {
                    derivedStateOf {
                        val layoutInfo = listState.layoutInfo
                        val center = (layoutInfo.viewportStartOffset + layoutInfo.viewportEndOffset) / 2
                        val centered = layoutInfo.visibleItemsInfo.firstOrNull { info ->
                            center in info.offset..(info.offset + info.size)
                        }
                        val index = centered?.index ?: listState.firstVisibleItemIndex
                        (index + 1).coerceIn(1, pageCount)
                    }
                }
                LaunchedEffect(currentPage) {
                    style.onScrollChanged(currentPage - 1)
                }

                val currentZoom by rememberUpdatedState(zoom)
                val currentSettled by rememberUpdatedState(settledZoom)
                val currentMaxWidthPx by rememberUpdatedState(viewportWidthPx)

                fun commitZoom(nextRaw: Float, focalX: Float? = null) {
                    val prev = currentSettled.coerceAtLeast(1f)
                    val next = if (nextRaw <= 1.05f) 1f else nextRaw.coerceIn(1f, 4f)
                    val ratio = next / prev
                    val anchorIdx = listState.firstVisibleItemIndex
                    val anchorOff = listState.firstVisibleItemScrollOffset
                    val oldHoriz = horizScroll.value
                    zoom = next
                    settledZoom = next
                    scope.launch {
                        if (next == 1f) {
                            horizScroll.scrollTo(0)
                        } else if (focalX != null) {
                            val targetX = ((oldHoriz + focalX) * ratio - focalX)
                                .roundToInt()
                                .coerceIn(0, (currentMaxWidthPx * (next - 1f)).roundToInt().coerceAtLeast(0))
                            horizScroll.scrollTo(targetX)
                        } else {
                            val targetX = (oldHoriz * ratio)
                                .roundToInt()
                                .coerceIn(0, (currentMaxWidthPx * (next - 1f)).roundToInt().coerceAtLeast(0))
                            horizScroll.scrollTo(targetX)
                        }
                        if (ratio != 1f) {
                            listState.scrollToItem(anchorIdx, (anchorOff * ratio).roundToInt().coerceAtLeast(0))
                        }
                    }
                }

                val liveScale = if (pinching) (zoom / settledZoom.coerceAtLeast(1f)).coerceIn(0.4f, 4f) else 1f
                val contentWidthDp = viewportWidthDp * settledZoom

                Box(
                    Modifier
                        .fillMaxSize()
                        .background(backdrop)
                        // Double-tap toggles fit-width and 2.2x centered at the tap point.
                        .pointerInput(file.path, pageCount) {
                            detectTapGestures(onDoubleTap = { tap ->
                                if (currentZoom > 1.05f) commitZoom(1f)
                                else commitZoom(2.2f, focalX = tap.x)
                            })
                        }
                        // Two-finger pinch zooms smoothly; single-finger drags pass through
                        // to native vertical LazyColumn + horizontalScroll panning.
                        .pointerInput(file.path, pageCount) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                var multiTouch = false
                                var lastCentroidX: Float? = null
                                try {
                                    do {
                                        val event = awaitPointerEvent(PointerEventPass.Initial)
                                        val pressed = event.changes.filter { it.pressed }
                                        if (pressed.size >= 2) {
                                            if (!multiTouch) {
                                                multiTouch = true
                                                pinching = true
                                            }
                                            if (pressed.all { it.previousPressed }) {
                                                val z = event.calculateZoom()
                                                val pan = event.calculatePan()
                                                if (z.isFinite() && z > 0f && z != 1f) {
                                                    zoom = (currentZoom * z).coerceIn(1f, 4f)
                                                }
                                                val centroid = pressed.fold(Offset.Zero) { sum, c -> sum + c.position } / pressed.size.toFloat()
                                                lastCentroidX = centroid.x
                                                if (pan.y.isFinite() && pan.y != 0f) {
                                                    listState.dispatchRawDelta(-pan.y / currentZoom.coerceAtLeast(1f))
                                                }
                                                if (pan.x.isFinite() && pan.x != 0f && currentSettled > 1.01f) {
                                                    horizScroll.dispatchRawDelta(-pan.x)
                                                }
                                            }
                                            event.changes.forEach { it.consume() }
                                        } else if (multiTouch) {
                                            event.changes.forEach { it.consume() }
                                        }
                                    } while (event.changes.any { it.pressed })
                                } finally {
                                    if (multiTouch) {
                                        pinching = false
                                        commitZoom(currentZoom, focalX = lastCentroidX)
                                    }
                                }
                            }
                        }
                        .horizontalScroll(horizScroll, enabled = settledZoom > 1.01f)
                ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .width(contentWidthDp)
                            .fillMaxHeight()
                            .graphicsLayer {
                                scaleX = liveScale
                                scaleY = liveScale
                                transformOrigin = TransformOrigin(0.5f, 0.5f)
                            },
                        // Bottom content padding keeps the final page clear of the
                        // corner action dots without clipping the viewport with a solid bar.
                        contentPadding = PaddingValues(start = 6.dp, end = 6.dp, top = 8.dp, bottom = 76.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(pageCount) { index ->
                            DocumentViews.PdfPage(pages, index, renderWidthPx)
                        }
                    }
                }

                // Compact draggable page scrubber along the leading edge for multi-page PDFs.
                if (pageCount > 3) {
                    PdfPageScrollbar(
                        currentPage = currentPage,
                        pageCount = pageCount,
                        onSeekPage = { target ->
                            scope.launch { listState.scrollToItem((target - 1).coerceIn(0, pageCount - 1)) }
                        },
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .fillMaxHeight()
                            .padding(top = 12.dp, bottom = 60.dp),
                    )
                }

                // Persistent floating page counter (and tap-to-reset zoom indicator).
                val pillLabel = if (zoom > 1.05f) {
                    "$currentPage / $pageCount · ${(zoom * 100).roundToInt()}%"
                } else {
                    "$currentPage / $pageCount"
                }
                Surface(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 14.dp, bottom = 14.dp)
                        .then(if (zoom > 1.05f) Modifier.clickable { commitZoom(1f) } else Modifier),
                    shape = RoundedCornerShape(999.dp),
                    color = colors.surface.copy(alpha = 0.92f),
                    shadowElevation = 3.dp,
                    border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.7f)),
                ) {
                    Text(
                        text = pillLabel,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurface,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun PdfPageScrollbar(
    currentPage: Int,
    pageCount: Int,
    onSeekPage: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    var trackHeightPx by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    val currentCount by rememberUpdatedState(pageCount)
    val seekCallback by rememberUpdatedState(onSeekPage)
    val primary = MaterialTheme.colorScheme.primary
    val subtle = MaterialTheme.colorScheme.onSurfaceVariant

    Box(
        modifier = modifier
            .width(24.dp)
            .onSizeChanged { trackHeightPx = it.height.toFloat() }
            .pointerInput(Unit) {
                val minThumbPx = 40.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val trackH = trackHeightPx
                    val maxIdx = (currentCount - 1).coerceAtLeast(1)
                    if (trackH <= 0f) return@awaitEachGesture
                    val thumbH = ScrollbarMath.thumbHeightPx(trackH, trackH / currentCount, maxIdx, minThumbPx)
                    down.consume()
                    dragging = true
                    seekCallback(ScrollbarMath.scrollValueForY(down.position.y, trackH, thumbH, maxIdx) + 1)
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.changes.count { it.pressed } >= 2) break
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            seekCallback(ScrollbarMath.scrollValueForY(change.position.y, trackH, thumbH, maxIdx) + 1)
                            change.consume()
                        }
                    } finally {
                        dragging = false
                    }
                }
            }
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val maxIdx = (pageCount - 1).coerceAtLeast(1)
            val minThumbPx = 40.dp.toPx()
            val thumbH = ScrollbarMath.thumbHeightPx(size.height, size.height / pageCount, maxIdx, minThumbPx)
            if (thumbH <= 0f) return@Canvas
            val thumbY = ScrollbarMath.thumbOffsetPx(size.height, thumbH, (currentPage - 1).coerceIn(0, maxIdx), maxIdx)
            val centerX = if (layoutDirection == LayoutDirection.Rtl) size.width - 7.dp.toPx() else 7.dp.toPx()
            val trackW = 2.dp.toPx()
            drawRoundRect(
                color = subtle.copy(alpha = if (dragging) 0.24f else 0.12f),
                topLeft = Offset(centerX - trackW / 2f, 0f),
                size = Size(trackW, size.height),
                cornerRadius = CornerRadius(trackW / 2f),
            )
            val thumbW = if (dragging) 8.dp.toPx() else 5.dp.toPx()
            drawRoundRect(
                color = if (dragging) primary.copy(alpha = 0.92f) else subtle.copy(alpha = 0.50f),
                topLeft = Offset(centerX - thumbW / 2f, thumbY),
                size = Size(thumbW, thumbH),
                cornerRadius = CornerRadius(thumbW / 2f),
            )
        }
    }
}

@Composable
private fun Centered(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { content() }
}

/** A document that cannot be shown says why: encrypted, empty, too large, or unsupported. */
@Composable
private fun EmptyPreview(failure: Throwable?) {
    val message = when (failure) {
        is DocumentText.EncryptedException -> R.string.err_doc_encrypted
        is DocumentText.EmptyException -> R.string.err_doc_empty
        is DocumentText.SourceTooLargeException, is DocumentText.TextTooLargeException,
        is DocumentText.PageLimitException -> R.string.err_doc_too_large
        else -> R.string.err_doc_unsupported
    }
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(
            text = stringResource(message),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 14.sp,
        )
    }
}
