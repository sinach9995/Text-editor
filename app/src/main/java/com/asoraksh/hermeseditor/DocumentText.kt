package com.asoraksh.hermeseditor

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.StringReader
import java.nio.charset.Charset
import java.text.SimpleDateFormat
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import java.util.TreeMap
import java.util.zip.ZipException
import java.util.zip.ZipFile
import javax.xml.parsers.SAXParserFactory
import kotlin.math.roundToLong

/**
 * Structural reader for documents the editor shows but cannot edit.
 *
 * Nothing here produces a text buffer: Word becomes paragraphs and tables with
 * their run properties, Excel becomes a grid of cells, and a PDF is drawn page
 * by page through [PdfPages]. The original file is never a save target.
 */
object DocumentText {

    enum class Format { TEXT, DOCX, XLSX, PDF, IMAGE, UNSUPPORTED }

    /** How a tab draws its document; null means the ordinary text editor. */
    enum class View { PDF, WORD, SHEET, IMAGE }

    /** Raw package ceiling, before parsing. PDFs are often larger than text files. */
    const val MAX_SOURCE_BYTES: Int = 50 * 1024 * 1024
    const val MAX_PDF_SOURCE_BYTES: Int = 200 * 1024 * 1024
    const val MAX_IMAGE_SOURCE_BYTES: Int = 80 * 1024 * 1024

    /**
     * Structure ceiling. A preview keeps every parsed run in the heap, so the
     * limit counts characters of document text rather than source bytes.
     */
    const val MAX_TEXT_CHARS: Int = 2_000_000

    private const val MAX_ENTRY_BYTES: Int = 32 * 1024 * 1024
    private const val MAX_PACKAGE_BYTES: Long = 64L * 1024 * 1024
    private const val MAX_BLOCKS: Int = 20_000
    private const val MAX_SHEET_ROWS: Int = 5_000
    private const val MAX_SHEET_COLUMNS: Int = 64

    /** Bytes inspected for a document type declaration before the XML parse. */
    private const val PROLOG_LIMIT: Int = 4096

    open class DocumentReadException(message: String) : Exception(message)
    class UnsupportedException : DocumentReadException("unsupported document format")
    class EmptyException : DocumentReadException("document has no readable content")
    class EncryptedException : DocumentReadException("document is password protected")
    class SourceTooLargeException(val limit: Int) : DocumentReadException("document exceeds $limit bytes")
    class TextTooLargeException(val limit: Int) : DocumentReadException("document text exceeds $limit characters")
    class PageLimitException(val limit: Int) : DocumentReadException("document exceeds $limit pages")

    // --- Content model -----------------------------------------------------

    enum class Align { START, CENTER, END }

    enum class ParagraphStyle { BODY, TITLE, HEADING, SUBHEADING, QUOTE }

    /** One formatted run of text inside a paragraph. */
    data class Span(
        val text: String,
        val bold: Boolean = false,
        val italic: Boolean = false,
        val underline: Boolean = false,
        val sizePt: Float = 0f,
        val strike: Boolean = false,
        val mono: Boolean = false,
        val url: String? = null,
    )

    sealed interface Block {
        data class Paragraph(
            val spans: List<Span>,
            val style: ParagraphStyle = ParagraphStyle.BODY,
            val align: Align = Align.START,
            val bullet: Boolean = false,
            val rtl: Boolean = false,
            val listLevel: Int = 0,
            val listMarker: String? = null,
        ) : Block

        data class Table(
            val rows: List<List<List<Span>>>,
            val headerRows: Int = 0,
        ) : Block

        data object Divider : Block
    }

    data class Cell(val text: String, val bold: Boolean = false, val numeric: Boolean = false)

    data class Sheet(
        val name: String,
        val rows: List<List<Cell>>,
        val columnWidths: List<Float>,
    )

    sealed interface Content {
        data class Word(val blocks: List<Block>) : Content
        data class Book(val sheets: List<Sheet>) : Content
    }

    fun format(name: String?, mime: String?): Format {
        val ext = name?.substringAfterLast('.', "")?.lowercase(Locale.US)
        when (ext) {
            "docx", "docm" -> return Format.DOCX
            "xlsx", "xlsm" -> return Format.XLSX
            "pdf" -> return Format.PDF
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif" -> return Format.IMAGE
            "txt", "md", "markdown", "text", "csv", "tsv", "log", "json", "xml" -> return Format.TEXT
            "doc", "xls", "ppt", "pptx" -> return Format.UNSUPPORTED
            "mp3", "m4a", "wav", "mp4", "mkv",
            "zip", "gz", "tar", "rar", "7z", "apk", "exe", "so", "bin" -> return Format.UNSUPPORTED
        }
        return when (mime?.lowercase(Locale.US)) {
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.ms-word.document.macroenabled.12" -> Format.DOCX
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.ms-excel.sheet.macroenabled.12" -> Format.XLSX
            "application/pdf" -> Format.PDF
            "application/msword", "application/vnd.ms-excel",
            "application/vnd.ms-powerpoint",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> Format.UNSUPPORTED
            else -> when {
                mime == null -> Format.TEXT
                mime.startsWith("image/", ignoreCase = true) -> Format.IMAGE
                mime.startsWith("audio/", ignoreCase = true) ||
                    mime.startsWith("video/", ignoreCase = true) -> Format.UNSUPPORTED
                // Unknown extensions and octet-stream are ordinary text: refusing
                // them would regress every README, LICENSE or config.ini that used
                // to open.
                else -> Format.TEXT
            }
        }
    }

    /** Preview kind for a file, or null when it belongs in the text editor. */
    fun view(name: String?, mime: String?): View? = when (format(name, mime)) {
        Format.PDF -> View.PDF
        Format.DOCX -> View.WORD
        Format.XLSX -> View.SHEET
        Format.IMAGE -> View.IMAGE
        else -> null
    }

    fun isRichFormat(format: Format): Boolean = when (format) {
        Format.DOCX, Format.XLSX, Format.PDF, Format.IMAGE -> true
        else -> false
    }

    fun isRichDocument(name: String?, mime: String?): Boolean = isRichFormat(format(name, mime))

    /** A cached rich document needs a real extension so a restart can parse it again. */
    fun cacheName(name: String, mime: String?): String {
        val known = setOf(".docx", ".docm", ".xlsx", ".xlsm", ".pdf", ".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp", ".heic", ".heif")
        val suffix = name.substringAfterLast('.', "").lowercase(Locale.US)
        if (known.any { suffix == it.drop(1) }) return name
        val extension = when (format(name, mime)) {
            Format.DOCX -> ".docx"
            Format.XLSX -> ".xlsx"
            Format.PDF -> ".pdf"
            Format.IMAGE -> when (mime?.lowercase(Locale.US)) {
                "image/png" -> ".png"
                "image/webp" -> ".webp"
                "image/gif" -> ".gif"
                "image/bmp" -> ".bmp"
                "image/heic", "image/heif" -> ".heic"
                else -> ".jpg"
            }
            else -> return name
        }
        return if (name.endsWith(extension, ignoreCase = true)) name else name + extension
    }

    fun maxSourceBytes(name: String?, mime: String?): Int = when (format(name, mime)) {
        Format.PDF -> MAX_PDF_SOURCE_BYTES
        Format.IMAGE -> MAX_IMAGE_SOURCE_BYTES
        else -> MAX_SOURCE_BYTES
    }

    fun defaultName(mime: String?): String = when (format(null, mime)) {
        Format.DOCX -> "Document.docx"
        Format.XLSX -> "Document.xlsx"
        Format.PDF -> "Document.pdf"
        Format.IMAGE -> "Image.jpg"
        else -> "Document.txt"
    }

    /** Parses a Word or Excel package. PDF and pictures are drawn from the file itself. */
    fun readContent(file: File, name: String?, mime: String?): Content {
        val limit = maxSourceBytes(name, mime)
        if (file.length() > limit) throw SourceTooLargeException(limit)
        return try {
            when (format(name, mime)) {
                Format.DOCX -> Content.Word(readDocx(file))
                Format.XLSX -> Content.Book(readXlsx(file))
                else -> throw UnsupportedException()
            }
        } catch (e: DocumentReadException) {
            throw e
        } catch (_: ZipException) {
            throw UnsupportedException()
        } catch (_: Exception) {
            throw UnsupportedException()
        }
    }

    // --- Word (.docx/.docm) ------------------------------------------------

    private fun readDocx(file: File): List<Block> {
        ZipFile(file).use { zip ->
            val budget = ByteBudget(MAX_PACKAGE_BYTES)
            val numbering = runCatching { readWordNumbering(zip, budget) }.getOrDefault(emptyMap())
            val links = runCatching { readWordLinks(zip, budget) }.getOrDefault(emptyMap())
            val handler = WordHandler(numbering, links)
            zip.openBounded("word/document.xml", budget).use { input -> parseXml(input, handler) }
            return handler.finish()
        }
    }

    /** Maps (numId, ilvl) -> OOXML numFmt ("decimal", "bullet", "lowerLetter", ...). */
    private fun readWordNumbering(zip: ZipFile, budget: ByteBudget): Map<Pair<String, Int>, String> {
        if (zip.getEntry("word/numbering.xml") == null) return emptyMap()
        val abstractLevels = HashMap<String, HashMap<Int, String>>()
        val numToAbstract = HashMap<String, String>()
        zip.openBounded("word/numbering.xml", budget).use { input ->
            parseXml(input, object : DefaultHandler() {
                private var currentAbstractId: String? = null
                private var currentLevel = 0
                private var currentNumId: String? = null

                override fun startElement(uri: String?, localName: String, qName: String?, attributes: Attributes?) {
                    when (localName) {
                        "abstractNum" -> currentAbstractId = attributes?.valueOfLocal("abstractNumId")
                        "lvl" -> currentLevel = attributes?.valueOfLocal("ilvl")?.toIntOrNull() ?: 0
                        "numFmt" -> {
                            val absId = currentAbstractId ?: return
                            val fmt = attributes?.valueOfLocal("val")?.lowercase(Locale.US) ?: return
                            abstractLevels.getOrPut(absId) { HashMap() }[currentLevel] = fmt
                        }
                        "num" -> currentNumId = attributes?.valueOfLocal("numId")
                        "abstractNumId" -> {
                            val numId = currentNumId ?: return
                            val absId = attributes?.valueOfLocal("val") ?: return
                            numToAbstract[numId] = absId
                        }
                    }
                }

                override fun endElement(uri: String?, localName: String, qName: String?) {
                    when (localName) {
                        "abstractNum" -> currentAbstractId = null
                        "num" -> currentNumId = null
                    }
                }
            })
        }
        val out = HashMap<Pair<String, Int>, String>()
        for ((numId, absId) in numToAbstract) {
            val levels = abstractLevels[absId] ?: continue
            for ((lvl, fmt) in levels) out[numId to lvl] = fmt
        }
        return out
    }

    /** Maps relationship id -> external http(s) URL from word/_rels/document.xml.rels. */
    private fun readWordLinks(zip: ZipFile, budget: ByteBudget): Map<String, String> {
        if (zip.getEntry("word/_rels/document.xml.rels") == null) return emptyMap()
        val out = HashMap<String, String>()
        zip.openBounded("word/_rels/document.xml.rels", budget).use { input ->
            parseXml(input, object : DefaultHandler() {
                override fun startElement(uri: String?, localName: String, qName: String?, attributes: Attributes?) {
                    if (localName != "Relationship") return
                    val id = attributes?.valueOfLocal("Id") ?: return
                    val mode = attributes.valueOfLocal("TargetMode")
                    if (!mode.equals("External", ignoreCase = true)) return
                    val target = attributes.valueOfLocal("Target")?.trim() ?: return
                    if (target.startsWith("https://", ignoreCase = true) || target.startsWith("http://", ignoreCase = true)) {
                        out[id] = target
                    }
                }
            })
        }
        return out
    }

    /**
     * Builds paragraphs, dividers, and tables. Word wraps every paragraph in
     * `<w:p>`; `<w:rPr>` decides bold/italic/underline/strike/mono/size, and
     * `<w:pPr>` carries style, alignment, RTL (`<w:bidi>`), and list info.
     */
    private class WordHandler(
        private val numbering: Map<Pair<String, Int>, String> = emptyMap(),
        private val links: Map<String, String> = emptyMap(),
    ) : DefaultHandler() {
        private val blocks = ArrayList<Block>()
        private val listCounters = HashMap<String, Int>()
        private var chars = 0
        private var fallbackDepth = 0

        // Current paragraph
        private var inParagraph = 0
        private var spans: MutableList<Span>? = null
        private var paragraphStyle = ParagraphStyle.BODY
        private var align = Align.START
        private var bullet = false
        private var explicitRtl: Boolean? = null
        private var hasNumPr = false
        private var listLevel = 0
        private var listNumId: String? = null
        private var pendingPageBreak = false

        // Current run & hyperlink
        private var bold = false
        private var italic = false
        private var underline = false
        private var strike = false
        private var mono = false
        private var sizePt = 0f
        private val linkStack = ArrayList<String?>()
        private var inRunProperties = 0
        private var inParagraphProperties = 0
        private var inNumPr = 0
        private var inText = 0
        private val pending = StringBuilder()

        // Current table
        private var table: ArrayList<MutableList<MutableList<Span>>>? = null
        private var row: MutableList<MutableList<Span>>? = null
        private var cell: MutableList<Span>? = null
        private var inRowProperties = 0
        private var rowIsHeader = false
        private var headerRowsCount = 0
        private var headerLocked = false

        private fun currentUrl(): String? = linkStack.lastOrNull { !it.isNullOrBlank() }

        override fun startElement(uri: String?, localName: String, qName: String?, attributes: Attributes?) {
            when (localName) {
                "Fallback" -> {
                    fallbackDepth++
                    return
                }
                "hyperlink" -> {
                    if (fallbackDepth > 0) return
                    linkStack.add(attributes?.valueOfLocal("id")?.let { links[it] })
                    return
                }
                "p" -> {
                    if (fallbackDepth > 0) return
                    // Sibling paragraphs inside a cell or nested paragraph (e.g.
                    // text box) start a new line without clobbering outer props.
                    if (cell?.isNotEmpty() == true) cell?.add(Span("\n"))
                    else if (inParagraph > 0 && spans?.isNotEmpty() == true) spans?.add(Span("\n"))
                    inParagraph++
                    if (inParagraph == 1) {
                        if (spans == null) spans = ArrayList()
                        paragraphStyle = ParagraphStyle.BODY
                        align = Align.START
                        bullet = false
                        explicitRtl = null
                        hasNumPr = false
                        listLevel = 0
                        listNumId = null
                    }
                    return
                }
                "pPr" -> {
                    if (fallbackDepth > 0) return
                    inParagraphProperties++
                    return
                }
                "numPr" -> {
                    if (fallbackDepth > 0 || inParagraphProperties == 0) return
                    inNumPr++
                    if (inParagraph == 1) {
                        hasNumPr = true
                        bullet = true
                    }
                    return
                }
                "rPr" -> {
                    if (fallbackDepth > 0) return
                    inRunProperties++
                    return
                }
                "r" -> {
                    if (fallbackDepth > 0) return
                    bold = false
                    italic = false
                    underline = false
                    strike = false
                    mono = false
                    sizePt = 0f
                    return
                }
                "t" -> {
                    if (fallbackDepth > 0) return
                    inText++
                    pending.setLength(0)
                    return
                }
                // w:tab and w:br are siblings of w:t, never children, so they
                // cannot ride in `pending` (the next w:t clears it).
                "tab" -> if (fallbackDepth == 0 && (spans != null || cell != null)) push(Span("\t"))
                "br", "cr" -> if (fallbackDepth == 0) {
                    if (attributes?.valueOfLocal("type").equals("page", ignoreCase = true) && cell == null) {
                        pendingPageBreak = true
                    } else if (inParagraph > 0 || cell != null) {
                        push(Span("\n"))
                    }
                }
                "tbl" -> {
                    if (fallbackDepth > 0) return
                    flushParagraph()
                    table = ArrayList()
                    headerRowsCount = 0
                    headerLocked = false
                    return
                }
                "tr" -> {
                    if (fallbackDepth > 0 || table == null) return
                    row = ArrayList()
                    rowIsHeader = false
                    return
                }
                "trPr" -> {
                    if (fallbackDepth > 0 || row == null) return
                    inRowProperties++
                    return
                }
                "tc" -> {
                    if (fallbackDepth > 0 || row == null) return
                    cell = ArrayList()
                    return
                }
            }
            if (fallbackDepth > 0) return
            when {
                inRowProperties > 0 && localName == "tblHeader" ->
                    rowIsHeader = !isFalse(attributes?.valueOfLocal("val"))
                inParagraph == 1 && localName == "pStyle" && inParagraphProperties > 0 ->
                    paragraphStyle = styleOf(attributes?.valueOfLocal("val"))
                inParagraph == 1 && localName == "jc" && inParagraphProperties > 0 ->
                    align = when (attributes?.valueOfLocal("val")?.lowercase(Locale.US)) {
                        "center" -> Align.CENTER
                        "right", "end" -> Align.END
                        else -> Align.START
                    }
                inParagraph == 1 && localName == "bidi" && inParagraphProperties > 0 ->
                    explicitRtl = !isFalse(attributes?.valueOfLocal("val"))
                inParagraph == 1 && inNumPr > 0 && localName == "ilvl" ->
                    listLevel = (attributes?.valueOfLocal("val")?.toIntOrNull() ?: 0).coerceIn(0, 6)
                inParagraph == 1 && inNumPr > 0 && localName == "numId" ->
                    listNumId = attributes?.valueOfLocal("val")?.takeIf { it.isNotBlank() && it != "0" }
                inRunProperties > 0 && localName == "b" -> bold = !isFalse(attributes?.valueOfLocal("val"))
                inRunProperties > 0 && localName == "i" -> italic = !isFalse(attributes?.valueOfLocal("val"))
                inRunProperties > 0 && (localName == "strike" || localName == "dstrike") ->
                    strike = !isFalse(attributes?.valueOfLocal("val"))
                inRunProperties > 0 && localName == "u" ->
                    underline = attributes?.valueOfLocal("val")?.lowercase(Locale.US) !in setOf("none", "0", "false")
                inRunProperties > 0 && localName == "rFonts" -> {
                    val font = (attributes?.valueOfLocal("ascii") ?: attributes?.valueOfLocal("hAnsi") ?: "").lowercase(Locale.US)
                    mono = "mono" in font || "courier" in font || "consolas" in font || "menlo" in font || "fira code" in font || "jetbrains" in font
                }
                inRunProperties > 0 && localName == "sz" ->
                    sizePt = (attributes?.valueOfLocal("val")?.toFloatOrNull() ?: 0f) / 2f
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (inText <= 0 || fallbackDepth > 0) return
            chars += length
            if (chars > MAX_TEXT_CHARS) throw TextTooLargeException(MAX_TEXT_CHARS)
            pending.append(ch, start, length)
        }

        override fun endElement(uri: String?, localName: String, qName: String?) {
            when (localName) {
                "Fallback" -> {
                    if (fallbackDepth > 0) fallbackDepth--
                    return
                }
                "hyperlink" -> {
                    if (fallbackDepth == 0 && linkStack.isNotEmpty()) linkStack.removeAt(linkStack.lastIndex)
                    return
                }
                "t" -> {
                    if (inText > 0) inText--
                    if (fallbackDepth == 0 && pending.isNotEmpty()) {
                        push(Span(pending.toString(), bold, italic, underline, sizePt, strike, mono, currentUrl()))
                        pending.setLength(0)
                    }
                    return
                }
                "rPr" -> {
                    if (inRunProperties > 0) inRunProperties--
                    return
                }
                "numPr" -> {
                    if (inNumPr > 0) inNumPr--
                    return
                }
                "pPr" -> {
                    if (inParagraphProperties > 0) inParagraphProperties--
                    return
                }
                "trPr" -> {
                    if (inRowProperties > 0) inRowProperties--
                    return
                }
                "p" -> {
                    if (fallbackDepth > 0) return
                    if (inParagraph > 0) inParagraph--
                    if (inParagraph == 0) {
                        flushParagraph()
                        if (pendingPageBreak) {
                            pendingPageBreak = false
                            if (blocks.isNotEmpty() && blocks.last() !is Block.Divider) {
                                blocks.add(Block.Divider)
                            }
                        }
                    }
                    return
                }
                "tc" -> {
                    if (fallbackDepth > 0) return
                    val target = cell
                    cell = null
                    row?.add(target ?: ArrayList())
                    spans = null
                    return
                }
                "tr" -> {
                    if (fallbackDepth > 0) return
                    val target = row
                    row = null
                    if (target != null) {
                        table?.add(target)
                        if (rowIsHeader && !headerLocked) headerRowsCount++
                        else headerLocked = true
                    }
                    return
                }
                "tbl" -> {
                    if (fallbackDepth > 0) return
                    val grid = table
                    table = null
                    if (grid != null && grid.isNotEmpty()) {
                        blocks.add(Block.Table(grid, headerRows = headerRowsCount))
                        if (blocks.size > MAX_BLOCKS) throw TextTooLargeException(MAX_TEXT_CHARS)
                    }
                    return
                }
            }
        }

        private fun push(span: Span) {
            if (span.text.isEmpty()) return
            val target = cell ?: spans ?: return
            target.add(span)
        }

        private fun flushParagraph() {
            val target = spans
            spans = null
            if (target == null) return
            val cleaned = target.filter { it.text.isNotEmpty() }
            if (cleaned.isEmpty()) return
            val openCell = cell
            if (openCell != null) {
                openCell.addAll(cleaned)
                return
            }
            var isBullet = bullet
            var marker: String? = null
            if (hasNumPr) {
                val numId = listNumId
                val fmt = if (numId != null) numbering[numId to listLevel] else null
                when (fmt) {
                    "decimal", "lowerletter", "upperletter", "lowerroman", "upperroman" -> {
                        for (lvl in (listLevel + 1)..6) listCounters.remove("$numId:$lvl")
                        val key = "$numId:$listLevel"
                        val n = (listCounters[key] ?: 0) + 1
                        listCounters[key] = n
                        isBullet = false
                        marker = formatListMarker(fmt, n)
                    }
                    "none" -> {
                        isBullet = false
                        marker = null
                    }
                    else -> {
                        isBullet = true
                        marker = "•"
                    }
                }
            }
            val rtl = explicitRtl ?: looksRtl(cleaned)
            blocks.add(Block.Paragraph(cleaned, paragraphStyle, align, isBullet, rtl, if (hasNumPr) listLevel else 0, marker))
            if (blocks.size > MAX_BLOCKS) throw TextTooLargeException(MAX_TEXT_CHARS)
        }

        private fun formatListMarker(fmt: String, n: Int): String = when (fmt) {
            "decimal" -> "$n."
            "lowerletter" -> "${toAlpha(n, upper = false)}."
            "upperletter" -> "${toAlpha(n, upper = true)}."
            "lowerroman" -> "${toRoman(n, upper = false)}."
            "upperroman" -> "${toRoman(n, upper = true)}."
            else -> "•"
        }

        private fun toAlpha(number: Int, upper: Boolean): String {
            var n = number.coerceAtLeast(1)
            val sb = StringBuilder()
            while (n > 0) {
                n--
                val base = if (upper) 'A' else 'a'
                sb.append((base.code + (n % 26)).toChar())
                n /= 26
            }
            return sb.reverse().toString()
        }

        private fun toRoman(number: Int, upper: Boolean): String {
            val table = listOf(
                1000 to "m", 900 to "cm", 500 to "d", 400 to "cd",
                100 to "c", 90 to "xc", 50 to "l", 40 to "xl",
                10 to "x", 9 to "ix", 5 to "v", 4 to "iv", 1 to "i",
            )
            var rem = number.coerceIn(1, 3999)
            val sb = StringBuilder()
            for ((v, sym) in table) {
                while (rem >= v) {
                    sb.append(sym)
                    rem -= v
                }
            }
            return if (upper) sb.toString().uppercase(Locale.US) else sb.toString()
        }

        private fun looksRtl(spans: List<Span>): Boolean {
            var arabic = 0
            var latin = 0
            for (span in spans) {
                for (ch in span.text) {
                    when {
                        ch in '؀'..'ۿ' || ch in 'ݐ'..'ݿ' || ch in 'ࢠ'..'ࣿ' || ch in 'ﭐ'..'﷿' || ch in 'ﹰ'..'﻿' -> arabic++
                        ch in 'A'..'Z' || ch in 'a'..'z' -> latin++
                    }
                    if (arabic + latin >= 200) break
                }
            }
            return arabic > 0 && arabic >= latin
        }

        fun finish(): List<Block> {
            flushParagraph()
            if (blocks.isEmpty()) throw EmptyException()
            return blocks
        }

        private fun styleOf(value: String?): ParagraphStyle {
            val name = value?.lowercase(Locale.US) ?: return ParagraphStyle.BODY
            return when {
                "title" in name -> ParagraphStyle.TITLE
                "subtitle" in name || "subheading" in name -> ParagraphStyle.SUBHEADING
                "heading" in name -> ParagraphStyle.HEADING
                "quote" in name -> ParagraphStyle.QUOTE
                else -> ParagraphStyle.BODY
            }
        }

        private fun isFalse(value: String?): Boolean =
            value != null && (value == "0" || value.equals("false", ignoreCase = true))
    }

    // --- Excel (.xlsx/.xlsm) ----------------------------------------------

    private data class SheetRef(val name: String, val relationId: String)

    /** Date formats plus the bold flag of a cell style, indexed by style id. */
    private data class CellStyle(val isDate: Boolean, val hasTime: Boolean, val bold: Boolean)

    private fun readXlsx(file: File): List<Sheet> {
        ZipFile(file).use { zip ->
            val budget = ByteBudget(MAX_PACKAGE_BYTES)
            val workbook = readWorkbook(zip, budget)
            if (workbook.sheets.isEmpty()) throw EmptyException()
            val relations = readRelations(zip, budget)
            val shared = readSharedStrings(zip, budget)
            val styles = readStyles(zip, budget)
            val out = ArrayList<Sheet>()
            for ((index, sheet) in workbook.sheets.withIndex()) {
                // A missing or unparsable relationship table must not hide the
                // whole workbook: fall back to the conventional sheet path.
                val path = relations[sheet.relationId]?.let { resolveWorkbookTarget(it) }
                    ?: "xl/worksheets/sheet${index + 1}.xml"
                if (zip.getEntry(path) == null) continue
                val handler = SheetHandler(shared, styles, workbook.date1904)
                zip.openBounded(path, budget).use { input -> parseXml(input, handler) }
                // An empty sheet is skipped, not fatal: a workbook whose first
                // tab is blank still has the data on its other tabs.
                val rows = runCatching { handler.rows() }.getOrNull() ?: continue
                out.add(Sheet(sheet.name, rows, handler.widths()))
            }
            if (out.isEmpty()) throw EmptyException()
            return out
        }
    }

    private data class Workbook(val sheets: List<SheetRef>, val date1904: Boolean)

    private fun readWorkbook(zip: ZipFile, budget: ByteBudget): Workbook {
        val sheets = ArrayList<SheetRef>()
        var date1904 = false
        zip.openBounded("xl/workbook.xml", budget).use { input ->
            parseXml(input, object : DefaultHandler() {
                override fun startElement(uri: String?, localName: String, qName: String?, attributes: Attributes?) {
                    if (localName == "workbookPr") {
                        val value = attributes?.valueOfLocal("date1904")
                        date1904 = value == "1" || value.equals("true", ignoreCase = true)
                        return
                    }
                    if (localName != "sheet") return
                    val name = attributes?.valueOfLocal("name")?.takeIf { it.isNotBlank() } ?: "Sheet"
                    val rel = attributes?.valueOfLocal("id") ?: ""
                    sheets.add(SheetRef(name, rel))
                }
            })
        }
        return Workbook(sheets, date1904)
    }

    private fun readRelations(zip: ZipFile, budget: ByteBudget): Map<String, String> {
        if (zip.getEntry("xl/_rels/workbook.xml.rels") == null) return emptyMap()
        val out = HashMap<String, String>()
        zip.openBounded("xl/_rels/workbook.xml.rels", budget).use { input ->
            parseXml(input, object : DefaultHandler() {
                override fun startElement(uri: String?, localName: String, qName: String?, attributes: Attributes?) {
                    if (localName != "Relationship") return
                    val id = attributes?.valueOfLocal("Id") ?: return
                    val target = attributes.valueOfLocal("Target") ?: return
                    out[id] = target
                }
            })
        }
        return out
    }

    private fun readSharedStrings(zip: ZipFile, budget: ByteBudget): List<String> {
        if (zip.getEntry("xl/sharedStrings.xml") == null) return emptyList()
        val out = ArrayList<String>()
        var totalChars = 0
        zip.openBounded("xl/sharedStrings.xml", budget).use { input ->
            parseXml(input, object : DefaultHandler() {
                private val current = StringBuilder()
                private var inItem = 0
                private var inText = 0
                private var inPhonetic = 0

                override fun startElement(uri: String?, localName: String, qName: String?, attributes: Attributes?) {
                    when (localName) {
                        "si" -> {
                            current.setLength(0)
                            inItem++
                        }
                        "rPh" -> inPhonetic++
                        "t" -> if (inItem > 0 && inPhonetic == 0) inText++
                    }
                }

                override fun characters(ch: CharArray, start: Int, length: Int) {
                    if (inText > 0) {
                        totalChars += length
                        if (totalChars > MAX_TEXT_CHARS) throw TextTooLargeException(MAX_TEXT_CHARS)
                        current.append(ch, start, length)
                    }
                }

                override fun endElement(uri: String?, localName: String, qName: String?) {
                    when (localName) {
                        "t" -> if (inText > 0) inText--
                        "rPh" -> if (inPhonetic > 0) inPhonetic--
                        "si" -> if (inItem > 0) {
                            out.add(current.toString())
                            inItem--
                        }
                    }
                }
            })
        }
        return out
    }

    private fun readStyles(zip: ZipFile, budget: ByteBudget): List<CellStyle> {
        if (zip.getEntry("xl/styles.xml") == null) return emptyList()
        val custom = HashMap<Int, String>()
        val fontBold = ArrayList<Boolean>()
        val styleFont = ArrayList<Int>()
        val styleFormat = ArrayList<Int>()
        zip.openBounded("xl/styles.xml", budget).use { input ->
            parseXml(input, object : DefaultHandler() {
                private var inCellXfs = false
                private var inFonts = false
                private var inFont = false
                private var fontIsBold = false

                override fun startElement(uri: String?, localName: String, qName: String?, attributes: Attributes?) {
                    when (localName) {
                        "numFmt" -> {
                            val id = attributes?.valueOfLocal("numFmtId")?.toIntOrNull() ?: return
                            custom[id] = attributes.valueOfLocal("formatCode") ?: ""
                        }
                        "fonts" -> inFonts = true
                        "font" -> if (inFonts) {
                            inFont = true
                            fontIsBold = false
                        }
                        "cellXfs" -> inCellXfs = true
                        "b" -> if (inFont) {
                            val value = attributes?.valueOfLocal("val")
                            fontIsBold = !(value == "0" || value.equals("false", ignoreCase = true))
                        }
                        "xf" -> if (inCellXfs) {
                            styleFormat.add(attributes?.valueOfLocal("numFmtId")?.toIntOrNull() ?: 0)
                            styleFont.add(attributes?.valueOfLocal("fontId")?.toIntOrNull() ?: 0)
                        }
                    }
                }

                override fun endElement(uri: String?, localName: String, qName: String?) {
                    when (localName) {
                        "font" -> if (inFont) {
                            inFont = false
                            fontBold.add(fontIsBold)
                        }
                        "fonts" -> inFonts = false
                        "cellXfs" -> inCellXfs = false
                    }
                }
            })
        }
        return styleFormat.mapIndexed { index, id ->
            val code = custom[id]
            val date = isDateFormat(id, code)
            val font = fontBold.getOrElse(styleFont.getOrElse(index) { 0 }) { false }
            CellStyle(date, date && hasTimeFormat(id, code), font)
        }
    }

    private class SheetHandler(
        private val shared: List<String>,
        private val styles: List<CellStyle>,
        private val date1904: Boolean,
    ) : DefaultHandler() {
        private val out = ArrayList<List<Cell>>()
        private val widths = HashMap<Int, Float>()
        private val row = TreeMap<Int, Cell>()
        private var nextColumn = 0
        private var currentColumn = 0
        private var currentType = ""
        private var currentStyle = -1
        private val currentValue = StringBuilder()
        private val inlineValue = StringBuilder()
        private var inValue = 0
        private var inInline = 0
        private var inInlineText = 0
        private var skipped = 0

        override fun startElement(uri: String?, localName: String, qName: String?, attributes: Attributes?) {
            when (localName) {
                "c" -> {
                    currentColumn = cellColumn(attributes?.valueOfLocal("r")) ?: nextColumn
                    currentType = attributes?.valueOfLocal("t") ?: ""
                    currentStyle = attributes?.valueOfLocal("s")?.toIntOrNull() ?: -1
                    currentValue.setLength(0)
                    inlineValue.setLength(0)
                }
                "v" -> inValue++
                "is" -> inInline++
                "t" -> if (inInline > 0) inInlineText++
                "col" -> {
                    val min = attributes?.valueOfLocal("min")?.toIntOrNull() ?: return
                    val max = attributes.valueOfLocal("max")?.toIntOrNull() ?: min
                    val width = attributes.valueOfLocal("width")?.toFloatOrNull() ?: return
                    for (column in min..minOf(max, MAX_SHEET_COLUMNS)) widths[column - 1] = width
                }
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            when {
                inValue > 0 -> currentValue.append(ch, start, length)
                inInlineText > 0 -> inlineValue.append(ch, start, length)
            }
        }

        override fun endElement(uri: String?, localName: String, qName: String?) {
            when (localName) {
                "v" -> if (inValue > 0) inValue--
                "t" -> if (inInlineText > 0) inInlineText--
                "is" -> if (inInline > 0) inInline--
                "c" -> {
                    if (currentColumn < MAX_SHEET_COLUMNS) {
                        val value = cell()
                        if (value.text.isNotEmpty()) row[currentColumn] = value
                    }
                    nextColumn = currentColumn + 1
                    currentType = ""
                    currentStyle = -1
                    currentValue.setLength(0)
                    inlineValue.setLength(0)
                }
                "row" -> {
                    // A gap in the middle of a sheet is meaningful, but the
                    // padding Excel leaves after the last row is not.
                    if (row.isNotEmpty()) {
                        val last = minOf(row.lastKey(), MAX_SHEET_COLUMNS - 1)
                        out.add((0..last).map { row[it] ?: EMPTY_CELL })
                    } else if (out.isNotEmpty() && skipped < 200) {
                        skipped++
                        out.add(emptyList())
                    }
                    row.clear()
                    nextColumn = 0
                    if (out.size > MAX_SHEET_ROWS) throw TextTooLargeException(MAX_TEXT_CHARS)
                }
            }
        }

        private fun cell(): Cell {
            val raw = currentValue.toString()
            val style = styles.getOrNull(currentStyle)
            val bold = style?.bold == true
            val text = when (currentType) {
                "s" -> raw.toIntOrNull()?.let { shared.getOrNull(it) } ?: ""
                "inlineStr" -> inlineValue.toString().ifBlank { raw }
                "b" -> if (raw.trim() == "1") "TRUE" else if (raw.isNotBlank()) "FALSE" else ""
                "str", "e" -> raw
                else -> if (style?.isDate == true) formatExcelDate(raw, style.hasTime, date1904) ?: raw else raw
            }.trim()
            val numeric = currentType.isEmpty() && text.isNotEmpty() &&
                text.replace(",", "").replace("%", "").toDoubleOrNull() != null
            return Cell(text, bold, numeric)
        }

        fun rows(): List<List<Cell>> {
            var last = out.size
            while (last > 0 && out[last - 1].all { it.text.isEmpty() }) last--
            if (last == 0) throw EmptyException()
            return out.subList(0, last)
        }

        fun widths(): List<Float> {
            if (widths.isEmpty()) return emptyList()
            val count = (widths.keys.maxOrNull() ?: return emptyList()) + 1
            return (0 until count).map { widths[it] ?: 0f }
        }
    }

    private val EMPTY_CELL = Cell("")

    private fun cellColumn(ref: String?): Int? {
        if (ref.isNullOrBlank()) return null
        var value = 0
        var seen = false
        for (ch in ref) {
            if (ch in 'A'..'Z') {
                value = value * 26 + (ch - 'A' + 1)
                seen = true
            } else if (ch in 'a'..'z') {
                value = value * 26 + (ch - 'a' + 1)
                seen = true
            } else {
                break
            }
        }
        return if (seen) value - 1 else null
    }

    private fun resolveWorkbookTarget(target: String): String {
        val clean = target.replace('\\', '/').removePrefix("/")
        val parts = ArrayList<String>()
        for (part in clean.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                else -> parts.add(part)
            }
        }
        val normalized = parts.joinToString("/")
        return if (normalized.startsWith("xl/")) normalized else "xl/$normalized"
    }

    private fun isDateFormat(id: Int, code: String?): Boolean {
        if (id in 14..22 || id in 27..36 || id in 45..47 || id in 50..58) return true
        val cleaned = formatCodeLetters(code) ?: return false
        return cleaned.any { it in "ymdhs" }
    }

    private fun hasTimeFormat(id: Int, code: String?): Boolean {
        if (id in 18..22 || id in 45..47) return true
        val cleaned = formatCodeLetters(code) ?: return false
        return cleaned.any { it == 'h' || it == 's' } || code?.contains("AM/PM", ignoreCase = true) == true
    }

    /** Drops quoted literals and bracketed decorations before looking for date tokens. */
    private fun formatCodeLetters(code: String?): String? {
        if (code.isNullOrBlank()) return null
        val out = StringBuilder(code.length)
        var quoted = false
        var bracketed = false
        for (ch in code) {
            when {
                ch == '"' -> quoted = !quoted
                bracketed -> if (ch == ']') bracketed = false
                !quoted && ch == '[' -> bracketed = true
                !quoted && ch == '\\' -> Unit
                !quoted -> out.append(ch.lowercaseChar())
            }
        }
        return out.toString()
    }

    private fun formatExcelDate(raw: String, hasTime: Boolean, date1904: Boolean): String? {
        val serial = raw.trim().toDoubleOrNull() ?: return null
        if (serial < 0 || serial > 2_958_465) return null
        val millis = (serial * 86_400_000.0).roundToLong()
        val calendar = GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
            clear()
            if (date1904) set(1904, 0, 1) else set(1899, 11, 30)
            timeInMillis += millis
        }
        val pattern = if (hasTime) "yyyy-MM-dd HH:mm" else "yyyy-MM-dd"
        return SimpleDateFormat(pattern, Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(calendar.time)
    }

    // --- OOXML plumbing ----------------------------------------------------

    private fun Attributes.valueOfLocal(name: String): String? {
        for (i in 0 until length) {
            val q = getQName(i) ?: continue
            if (q == name || q.endsWith(":$name")) return getValue(i)
        }
        return null
    }

    private class ByteBudget(var remaining: Long)

    private fun ZipFile.openBounded(path: String, budget: ByteBudget? = null): InputStream {
        val entry = getEntry(path) ?: throw UnsupportedException()
        if (entry.isDirectory) throw UnsupportedException()
        if (entry.size > MAX_ENTRY_BYTES) throw SourceTooLargeException(MAX_ENTRY_BYTES)
        return BoundedInputStream(getInputStream(entry), MAX_ENTRY_BYTES, budget)
    }

    private fun parseXml(input: InputStream, handler: DefaultHandler) {
        val buffered = if (input is BufferedInputStream) input else BufferedInputStream(input, PROLOG_LIMIT + 1)
        val head = ByteArray(PROLOG_LIMIT)
        buffered.mark(PROLOG_LIMIT + 1)
        // The platform SAX factory ignores disallow-doctype-decl on some API
        // levels, so refuse a document type declaration before parsing. OOXML
        // never needs one, and this is what stops entity-expansion bombs.
        rejectDoctype(buffered, head)
        buffered.reset()
        val factory = SAXParserFactory.newInstance()
        factory.isNamespaceAware = true
        runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        val reader = factory.newSAXParser().xmlReader
        reader.contentHandler = handler
        reader.entityResolver = org.xml.sax.EntityResolver { _, _ -> InputSource(StringReader("")) }
        reader.parse(InputSource(buffered))
    }

    /**
     * Rejects an XML document type declaration by walking the prolog: comments,
     * processing instructions and whitespace are skipped, and the first real
     * markup token decides. A DTD can only live in the prolog, so this cannot be
     * bypassed with UTF-16, leading padding, or a short stream read — and it does
     * not false-positive on "<!DOCTYPE" appearing inside document text.
     */
    private fun rejectDoctype(buffered: BufferedInputStream, head: ByteArray) {
        var read = 0
        while (read < head.size) {
            val n = buffered.read(head, read, head.size - read)
            if (n <= 0) break
            read += n
        }
        if (read <= 0) return
        val text = decodeHead(head, read)
        var i = 0
        while (i < text.length) {
            while (i < text.length && text[i].isWhitespace()) i++
            if (i >= text.length) break
            if (text[i] != '<') throw UnsupportedException()
            if (text.startsWith("<?", i)) {
                val end = text.indexOf("?>", i + 2)
                if (end < 0) throw UnsupportedException()
                i = end + 2
                continue
            }
            if (text.startsWith("<!--", i)) {
                val end = text.indexOf("-->", i + 4)
                if (end < 0) throw UnsupportedException()
                i = end + 3
                continue
            }
            if (text.regionMatches(i, "<!DOCTYPE", 0, 9, ignoreCase = true)) {
                throw UnsupportedException()
            }
            // Any other markup declaration (<!ELEMENT ...>, <!ENTITY ...>) is
            // equally outside OOXML; a real element starts the root and is safe.
            if (text.startsWith("<!", i)) throw UnsupportedException()
            return
        }
        // The prolog outlived the scan window: not a document we accept.
        throw UnsupportedException()
    }

    private fun decodeHead(bytes: ByteArray, length: Int): String {
        val start: Int
        val charset: Charset
        when {
            length >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte() -> {
                start = 3; charset = Charsets.UTF_8
            }
            length >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> {
                start = 2; charset = Charsets.UTF_16LE
            }
            length >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> {
                start = 2; charset = Charsets.UTF_16BE
            }
            // UTF-16 without a BOM: "<\0" or "\0<" gives it away.
            length >= 2 && bytes[0] == 0.toByte() -> {
                start = 0; charset = Charsets.UTF_16BE
            }
            length >= 2 && bytes[1] == 0.toByte() -> {
                start = 0; charset = Charsets.UTF_16LE
            }
            else -> {
                start = 0; charset = Charsets.ISO_8859_1
            }
        }
        return String(bytes, start, length - start, charset)
    }

    private class BoundedInputStream(
        input: InputStream,
        private val limit: Int,
        private val budget: ByteBudget? = null,
    ) : FilterInputStream(input) {
        private var total = 0L

        override fun read(): Int {
            val value = super.read()
            if (value >= 0) {
                total++
                if (total > limit) throw SourceTooLargeException(limit)
                charge(1)
            }
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            // Never ask the underlying stream for more than the caller's own
            // length: writing a byte past its window corrupts the caller's array.
            val allowed = budget?.let { b -> b.remaining.coerceAtMost(length.toLong()).toInt() } ?: length
            if (allowed <= 0) throw SourceTooLargeException(MAX_PACKAGE_BYTES.toInt())
            val read = super.read(buffer, offset, allowed)
            if (read > 0) {
                total += read
                if (total > limit) throw SourceTooLargeException(limit)
                charge(read)
            }
            return read
        }

        override fun skip(byteCount: Long): Long {
            var skipped = 0L
            val scratch = ByteArray(8192)
            while (skipped < byteCount) {
                val want = minOf(byteCount - skipped, scratch.size.toLong()).toInt()
                val read = read(scratch, 0, want)
                if (read <= 0) break
                skipped += read
            }
            return skipped
        }

        private fun charge(bytes: Int) {
            val left = budget ?: return
            left.remaining -= bytes
            if (left.remaining < 0) throw SourceTooLargeException(MAX_PACKAGE_BYTES.toInt())
        }
    }
}
