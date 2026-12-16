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
    )

    sealed interface Block {
        data class Paragraph(
            val spans: List<Span>,
            val style: ParagraphStyle = ParagraphStyle.BODY,
            val align: Align = Align.START,
            val bullet: Boolean = false,
        ) : Block

        data class Table(val rows: List<List<List<Span>>>) : Block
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

    /**
     * What the file really is. A name or a MIME type that names a format wins,
     * because a `.csv` is text even when its bytes say nothing; only when both
     * are silent (no extension, `application/octet-stream`) are the bytes read.
     * Telegram and several pickers hand over a document as "photo" or
     * "خبر فوری" with no suffix, and reading those bytes as text is how a PDF
     * used to arrive as garbage instead of pages.
     */
    fun formatOf(file: File, name: String?, mime: String?): Format {
        val named = format(name, mime)
        return if (named == Format.TEXT) sniff(file) else named
    }

    /** The format of the bytes themselves, or TEXT when nothing matches. */
    fun sniff(file: File): Format {
        val head = ByteArray(16)
        val read = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(0)
        val known = sniff(head, read)
        if (known != Format.TEXT) return known
        // A zip is a Word or an Excel package and its entry list is the only
        // thing that says which; any other archive stays text, as it always was.
        if (read >= 2 && nibble(head[0]) == 0x50 && nibble(head[1]) == 0x4B) {
            return runCatching {
                ZipFile(file).use { zip ->
                    when {
                        zip.getEntry("word/document.xml") != null -> Format.DOCX
                        zip.getEntry("xl/workbook.xml") != null -> Format.XLSX
                        else -> Format.TEXT
                    }
                }
            }.getOrDefault(Format.TEXT)
        }
        return Format.TEXT
    }

    private fun nibble(byte: Byte): Int = byte.toInt() and 0xFF

    /** The format of a file's first bytes; TEXT when nothing matches. */
    fun sniff(head: ByteArray, read: Int = head.size): Format {
        if (read < 4) return Format.TEXT
        fun ascii(from: Int, count: Int) =
            if (read >= from + count) String(head, from, count, Charsets.US_ASCII) else ""
        return when {
            ascii(0, 5) == "%PDF-" -> Format.PDF
            nibble(head[0]) == 0xFF && nibble(head[1]) == 0xD8 && nibble(head[2]) == 0xFF -> Format.IMAGE
            nibble(head[0]) == 0x89 && ascii(1, 3) == "PNG" -> Format.IMAGE
            ascii(0, 4) == "GIF8" -> Format.IMAGE
            ascii(0, 4) == "RIFF" && ascii(8, 4) == "WEBP" -> Format.IMAGE
            // The four reserved bytes of a bitmap header are always zero.
            nibble(head[0]) == 0x42 && nibble(head[1]) == 0x4D &&
                read >= 10 && head[6].toInt() == 0 && head[7].toInt() == 0 &&
                head[8].toInt() == 0 && head[9].toInt() == 0 -> Format.IMAGE
            ascii(4, 4) == "ftyp" &&
                ascii(8, 4) in setOf("heic", "heix", "hevc", "heif", "mif1", "msf1") -> Format.IMAGE
            else -> Format.TEXT
        }
    }

    /** Preview kind for a file, or null when it belongs in the text editor. */
    fun view(name: String?, mime: String?): View? = view(format(name, mime))

    fun view(format: Format): View? = when (format) {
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

    fun maxSourceBytes(name: String?, mime: String?): Int = maxSourceBytes(format(name, mime))

    fun maxSourceBytes(format: Format): Int = when (format) {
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
        val format = formatOf(file, name, mime)
        val limit = maxSourceBytes(format)
        if (file.length() > limit) throw SourceTooLargeException(limit)
        return try {
            when (format) {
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
        val handler = WordHandler()
        ZipFile(file).use { zip ->
            val budget = ByteBudget(MAX_PACKAGE_BYTES)
            zip.openBounded("word/document.xml", budget).use { input -> parseXml(input, handler) }
        }
        return handler.finish()
    }

    /**
     * Builds paragraphs and tables. Word wraps every paragraph in `<w:p>`; the
     * run properties inside `<w:rPr>` decide bold/italic/size, and `<w:pPr>`
     * carries the paragraph style, alignment and bullet flag.
     */
    private class WordHandler : DefaultHandler() {
        private val blocks = ArrayList<Block>()
        private var chars = 0
        private var fallbackDepth = 0

        // Current paragraph
        private var inParagraph = 0
        private var spans: MutableList<Span>? = null
        private var paragraphStyle = ParagraphStyle.BODY
        private var align = Align.START
        private var bullet = false

        // Current run
        private var bold = false
        private var italic = false
        private var underline = false
        private var sizePt = 0f
        private var inRunProperties = 0
        private var inParagraphProperties = 0
        private var inText = 0
        private val pending = StringBuilder()

        // Current table
        private var table: ArrayList<MutableList<MutableList<Span>>>? = null
        private var row: MutableList<MutableList<Span>>? = null
        private var cell: MutableList<Span>? = null

        override fun startElement(uri: String?, localName: String, qName: String?, attributes: Attributes?) {
            when (localName) {
                "Fallback" -> {
                    fallbackDepth++
                    return
                }
                "p" -> {
                    if (fallbackDepth > 0) return
                    // Sibling paragraphs inside one cell start a new line; the
                    // first one does not (inParagraph is already 0 here).
                    if (cell?.isNotEmpty() == true) cell?.add(Span("\n"))
                    inParagraph++
                    if (spans == null) spans = ArrayList()
                    paragraphStyle = ParagraphStyle.BODY
                    align = Align.START
                    bullet = false
                    return
                }
                "pPr" -> {
                    if (fallbackDepth > 0) return
                    inParagraphProperties++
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
                // cannot ride in `pending` (the next w:t clears it). They are
                // pushed as their own run content instead.
                "tab" -> if (fallbackDepth == 0 && spans != null || cell != null) push(Span("\t"))
                "br", "cr" -> if (fallbackDepth == 0 && (inParagraph > 0 || cell != null)) push(Span("\n"))
                "tbl" -> {
                    if (fallbackDepth > 0) return
                    flushParagraph()
                    table = ArrayList()
                    return
                }
                "tr" -> {
                    if (fallbackDepth > 0 || table == null) return
                    row = ArrayList()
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
                localName == "pStyle" && inParagraphProperties > 0 ->
                    paragraphStyle = styleOf(attributes?.valueOfLocal("val"))
                localName == "jc" && inParagraphProperties > 0 ->
                    align = when (attributes?.valueOfLocal("val")?.lowercase(Locale.US)) {
                        "center" -> Align.CENTER
                        "right", "end" -> Align.END
                        else -> Align.START
                    }
                localName == "numPr" && inParagraphProperties > 0 -> bullet = true
                inRunProperties > 0 && localName == "b" -> bold = !isFalse(attributes?.valueOfLocal("val"))
                inRunProperties > 0 && localName == "i" -> italic = !isFalse(attributes?.valueOfLocal("val"))
                // w:u carries "none" when a style turns underline back off.
                inRunProperties > 0 && localName == "u" ->
                    underline = attributes?.valueOfLocal("val")?.lowercase(Locale.US) !in setOf("none", "0", "false")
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
                "t" -> {
                    if (inText > 0) inText--
                    if (fallbackDepth == 0 && pending.isNotEmpty()) {
                        push(Span(pending.toString(), bold, italic, underline, sizePt))
                        pending.setLength(0)
                    }
                    return
                }
                "rPr" -> {
                    if (inRunProperties > 0) inRunProperties--
                    return
                }
                "pPr" -> {
                    if (inParagraphProperties > 0) inParagraphProperties--
                    return
                }
                "p" -> {
                    if (fallbackDepth > 0) return
                    if (inParagraph > 0) inParagraph--
                    if (inParagraph == 0) flushParagraph()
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
                    if (target != null) table?.add(target)
                    return
                }
                "tbl" -> {
                    if (fallbackDepth > 0) return
                    val grid = table
                    table = null
                    if (grid != null && grid.isNotEmpty()) {
                        blocks.add(Block.Table(grid))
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
            blocks.add(Block.Paragraph(cleaned, paragraphStyle, align, bullet))
            if (blocks.size > MAX_BLOCKS) throw TextTooLargeException(MAX_TEXT_CHARS)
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
