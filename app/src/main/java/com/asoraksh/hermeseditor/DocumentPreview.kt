package com.asoraksh.hermeseditor

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The read-only surface a document tab shows instead of the text editor.
 *
 * A PDF is drawn page by page, Word and Excel are laid out from their own
 * structure, and a picture is displayed as-is. Nothing here is editable, and no
 * document is ever turned into an editable text buffer.
 */
@Composable
fun DocumentPreview(view: DocumentText.View, uri: String, modifier: Modifier = Modifier) {
    val file = remember(uri) { runCatching { Uri.parse(uri).path }.getOrNull()?.let(::File) }
    // A picture may still live behind a content:// grant (a tab restored from
    // v1.9.0), so only a document that needs random access to a private file is
    // rejected here.
    if (file == null || (!file.isFile && view != DocumentText.View.IMAGE)) {
        EmptyPreview(null)
        return
    }
    when (view) {
        DocumentText.View.IMAGE ->
            Box(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
                DocumentViews.Picture(uri, Modifier.fillMaxWidth())
            }
        DocumentText.View.PDF -> PdfPreview(file, modifier)
        DocumentText.View.WORD, DocumentText.View.SHEET -> WordOrSheetPreview(file, uri, modifier)
    }
}

/**
 * Word and Excel are parsed off the frame thread. [key] on the uri is what makes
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
                Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    DocumentViews.WordBody(content.blocks)
                }
            is DocumentText.Content.Book -> SheetPreview(content.sheets, modifier)
        }
    }
}

@Composable
private fun SheetPreview(sheets: List<DocumentText.Sheet>, modifier: Modifier = Modifier) {
    var selected by remember(sheets) { mutableIntStateOf(0) }
    val sheet = sheets.getOrNull(selected) ?: sheets.first()
    Column(modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (sheets.size > 1) {
                // A workbook is a stack of sheets, so the reader needs a way to
                // pick one instead of scrolling past every sheet in turn.
                for ((index, item) in sheets.withIndex()) {
                    FilterChip(
                        selected = index == selected,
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
        // The grid itself scrolls both ways; its rows are lazy, so a 5,000-row
        // sheet only composes what fits on screen.
        Box(
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.background)
                .horizontalScroll(rememberScrollState())
        ) {
            DocumentViews.SheetBody(sheet, Modifier.width(DocumentViews.gridWidth(sheet)))
        }
    }
}

@Composable
private fun PdfPreview(file: File, modifier: Modifier = Modifier) {
    val pages = remember(file.path) { PdfPages(file) }
    var pageCount by remember(file.path) { mutableIntStateOf(0) }
    var failure by remember(file.path) { mutableStateOf<Throwable?>(null) }
    // The document is released off the frame thread; PdfPages.close() only
    // marks the tab closed and hands the file handle to a worker.
    DisposableEffect(pages) { onDispose { pages.close() } }
    LaunchedEffect(file.path) {
        val opened = withContext(Dispatchers.IO) { runCatching { pages.prepare() } }
        pageCount = opened.getOrDefault(0)
        failure = opened.exceptionOrNull() ?: if (pageCount == 0) DocumentText.EmptyException() else null
    }
    val problem = failure
    BoxWithConstraints(modifier.fillMaxSize()) {
        val widthPx = with(LocalDensity.current) { (maxWidth - 24.dp).toPx() }.toInt().coerceAtLeast(320)
        when {
            problem != null -> EmptyPreview(problem)
            pageCount == 0 -> Centered { CircularProgressIndicator() }
            else -> LazyColumn(Modifier.fillMaxSize()) {
                item {
                    Text(
                        pluralStringResource(R.plurals.pdf_page_count, pageCount, pageCount),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 14.dp, top = 6.dp, bottom = 2.dp),
                    )
                }
                items(pageCount) { index ->
                    // Only pages near the viewport are drawn, so a 150 MB file
                    // never holds more than a few bitmaps in memory.
                    DocumentViews.PdfPage(pages, index, widthPx)
                    Text(
                        text = "${index + 1}",
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 14.dp, bottom = 10.dp),
                    )
                }
            }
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
