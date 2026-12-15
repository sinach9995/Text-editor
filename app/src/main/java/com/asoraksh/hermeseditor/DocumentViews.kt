package com.asoraksh.hermeseditor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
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
 * Each composable draws what the document *looks like* — a page bitmap for a
 * PDF, laid-out paragraphs and tables for Word, a cell grid for Excel — instead
 * of dumping extracted text into the editor.
 */
object DocumentViews {

    // --- Word --------------------------------------------------------------

    @Composable
    fun WordBody(blocks: List<DocumentText.Block>, modifier: Modifier = Modifier) {
        Column(modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp)) {
            for (block in blocks) {
                when (block) {
                    is DocumentText.Block.Paragraph -> WordParagraph(block)
                    is DocumentText.Block.Table -> WordTable(block)
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }

    @Composable
    private fun WordParagraph(block: DocumentText.Block.Paragraph) {
        val colors = MaterialTheme.colorScheme
        val baseSize = when (block.style) {
            DocumentText.ParagraphStyle.TITLE -> 24.sp
            DocumentText.ParagraphStyle.HEADING -> 19.sp
            DocumentText.ParagraphStyle.SUBHEADING -> 16.sp
            DocumentText.ParagraphStyle.QUOTE -> 14.sp
            DocumentText.ParagraphStyle.BODY -> 14.sp
        }
        val align = when (block.align) {
            DocumentText.Align.CENTER -> TextAlign.Center
            DocumentText.Align.END -> TextAlign.End
            DocumentText.Align.START -> TextAlign.Start
        }
        // A run can be larger than its paragraph style; the line box has to grow
        // with it or a big run overlaps the line above.
        val largestRun = block.spans.maxOfOrNull { it.sizePt } ?: 0f
        // Runs keep their own bold/italic/size, the way the document set them.
        val annotated = buildAnnotatedString {
            for (span in block.spans) {
                withStyle(
                    SpanStyle(
                        fontWeight = if (span.bold) FontWeight.Bold else null,
                        fontStyle = if (span.italic) FontStyle.Italic else null,
                        textDecoration = if (span.underline) TextDecoration.Underline else null,
                        fontSize = if (span.sizePt > 0f) span.sizePt.sp else baseSize,
                        color = if (block.style == DocumentText.ParagraphStyle.QUOTE) colors.onSurfaceVariant else colors.onBackground,
                    )
                ) { append(span.text) }
            }
        }
        Row(Modifier.fillMaxWidth()) {
            if (block.bullet) {
                Text("•", fontSize = baseSize, color = colors.primary, modifier = Modifier.padding(end = 6.dp))
            }
            Text(
                text = annotated,
                fontSize = baseSize,
                lineHeight = (maxOf(baseSize.value, largestRun) * 1.45f).sp,
                textAlign = align,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    @Composable
    private fun WordTable(block: DocumentText.Block.Table) {
        val colors = MaterialTheme.colorScheme
        // A Word table can be narrower than the screen; columns share the width
        // equally because OOXML grid widths are optional and often absent.
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(6.dp))
                .background(colors.surfaceVariant)
                .padding(1.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            for (row in block.rows) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    for (cell in row) {
                        val text = cell.joinToString("") { it.text }
                        Text(
                            text = text,
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier
                                .weight(1f)
                                .background(colors.surface)
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        )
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
        LazyColumn(modifier) {
            itemsIndexed(sheet.rows) { index, row ->
                // The first row of a sheet is usually its header; tint it so the
                // grid reads like a spreadsheet rather than a wall of numbers.
                val header = index == 0
                Row(Modifier.fillMaxWidth()) {
                    Box(
                        Modifier
                            .width(ROW_NUMBER_WIDTH)
                            .background(if (header) colors.surfaceVariant else colors.surface)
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
     * Draws one page at a time. A 150 MB PDF has thousands of possible pages;
     * rendering them all up front would exhaust a phone, so a page is drawn when
     * it scrolls into view and its bitmap is released afterwards.
     */
    @Composable
    fun PdfPage(pages: PdfPages, index: Int, widthPx: Int, modifier: Modifier = Modifier) {
        var bitmap by remember(pages, index, widthPx) { mutableStateOf<Bitmap?>(null) }
        var failed by remember(pages, index, widthPx) { mutableStateOf(false) }
        LaunchedEffect(pages, index, widthPx) {
            // currentCoroutineContext() is a suspend call, so the job is captured
            // here and the render only gets a plain isActive() check.
            val job = currentCoroutineContext()
            val drawn = withContext(Dispatchers.IO) {
                runCatching {
                    pages.render(index, widthPx) { job.isActive }
                }.getOrNull()
            }
            bitmap = drawn
            // A page that left the viewport returns null without failing; only a
            // page that is still wanted and still cannot be drawn is an error.
            if (drawn == null && job.isActive) failed = true
        }
        val page = bitmap
        Box(
            modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(androidx.compose.ui.graphics.Color.White),
            contentAlignment = Alignment.Center,
        ) {
            when {
                page != null -> Image(
                    bitmap = page.asImageBitmap(),
                    contentDescription = null,
                    // The bitmap is drawn at the view's width; fill it exactly so
                    // a clamped scale does not leave the page narrower than the
                    // screen with white margins.
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(page.width.toFloat() / page.height.toFloat()),
                    contentScale = ContentScale.FillWidth,
                )
                failed -> Text(
                    stringResource(R.string.err_doc_unsupported),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(24.dp),
                )
                // A portrait placeholder: a short block would fit five or six
                // pages on screen, and each one would start a full render.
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
        LaunchedEffect(uri) {
            val loaded = withContext(Dispatchers.IO) { decode(context, uri) }
            bitmap = loaded
            failed = loaded == null
        }
        Box(modifier, contentAlignment = Alignment.Center) {
            val image = bitmap
            when {
                image != null -> Image(
                    bitmap = image.asImageBitmap(),
                    contentDescription = null,
                    // The picture keeps its own ratio and the tab scrolls, so a
                    // tall photo is taller than the screen instead of clipped.
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(image.width.toFloat() / image.height.toFloat()),
                    contentScale = ContentScale.Fit,
                )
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
