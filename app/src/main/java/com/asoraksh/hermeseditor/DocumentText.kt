package com.asoraksh.hermeseditor

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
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
 * Local text extraction for documents the editor cannot edit in place.
 *
 * Word and Excel are OOXML zip packages; PDF text comes from [PdfText]. These
 * files open through the same path as plain text, but the original file is
 * never used as a save target. The caller marks the tab read-only and Save
 * becomes Save As, so a .docx/.xlsx/.pdf can never be replaced by plain text.
 */
object DocumentText {

    enum class Format { TEXT, DOCX, XLSX, PDF, IMAGE, UNSUPPORTED }

    /** Raw package ceiling, before extraction. PDFs are often larger than text files. */
    const val MAX_SOURCE_BYTES: Int = 50 * 1024 * 1024
    const val MAX_PDF_SOURCE_BYTES: Int = 200 * 1024 * 1024
    const val MAX_IMAGE_SOURCE_BYTES: Int = 80 * 1024 * 1024

    /** Extracted text ceiling; the tab budget is 6M characters in total. */
    const val MAX_TEXT_CHARS: Int = 4_000_000

    private const val MAX_ENTRY_BYTES: Int = 32 * 1024 * 1024
    private const val MAX_PACKAGE_BYTES: Long = 64L * 1024 * 1024
    private const val MAX_PDF_PAGES: Int = 1000

    /** Bytes inspected for a document type declaration before the XML parse. */
    private const val PROLOG_LIMIT: Int = 4096

    open class DocumentReadException(message: String) : Exception(message)
    class UnsupportedException : DocumentReadException("unsupported document format")
    class EmptyException : DocumentReadException("document has no readable text")
    class EncryptedException : DocumentReadException("document is password protected")
    class SourceTooLargeException(val limit: Int) : DocumentReadException("document exceeds $limit bytes")
    class TextTooLargeException(val limit: Int) : DocumentReadException("document text exceeds $limit characters")
    class PageLimitException(val limit: Int) : DocumentReadException("document exceeds $limit pages")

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

    fun isRichFormat(format: Format): Boolean =
        format == Format.DOCX || format == Format.XLSX || format == Format.PDF || format == Format.IMAGE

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

    fun extract(file: File, name: String?, mime: String?): String {
        val limit = maxSourceBytes(name, mime)
        if (file.length() > limit) throw SourceTooLargeException(limit)
        return try {
            when (format(name, mime)) {
                Format.TEXT -> BoundedReader.readText(file)
                Format.DOCX -> readDocx(file)
                Format.XLSX -> readXlsx(file)
                Format.PDF -> PdfText.extract(file, MAX_TEXT_CHARS, MAX_PDF_PAGES)
                Format.IMAGE -> throw UnsupportedException()
                Format.UNSUPPORTED -> throw UnsupportedException()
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

    private fun readDocx(file: File): String {
        val out = BoundedText(MAX_TEXT_CHARS)
        ZipFile(file).use { zip ->
            val budget = ByteBudget(MAX_PACKAGE_BYTES)
            zip.openBounded("word/document.xml", budget).use { input -> parseXml(input, WordHandler(out)) }
        }
        return out.finish()
    }

    private class WordHandler(private val out: BoundedText) : DefaultHandler() {
        private var textDepth = 0
        private var runDepth = 0
        private var fallbackDepth = 0
        private var tableDepth = 0
        private var cellDepth = 0
        private var firstCell = true

        override fun startElement(uri: String?, localName: String, qName: String?, attributes: Attributes?) {
            if (localName == "Fallback") {
                fallbackDepth++
                return
            }
            if (fallbackDepth > 0) return
            when (localName) {
                "r" -> runDepth++
                "t" -> textDepth++
                "tab" -> if (runDepth > 0) out.append('\t')
                "br", "cr" -> out.append('\n')
                "tbl" -> {
                    tableDepth++
                    out.newLineIfNeeded()
                }
                "tr" -> {
                    out.newLineIfNeeded()
                    firstCell = true
                }
                "tc" -> {
                    if (tableDepth > 0) {
                        out.trimEndSpaces()
                        if (!firstCell) out.append('\t')
                        firstCell = false
                    }
                    cellDepth++
                }
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (textDepth > 0 && fallbackDepth == 0) out.append(ch, start, length)
        }

        override fun endElement(uri: String?, localName: String, qName: String?) {
            if (localName == "Fallback") {
                if (fallbackDepth > 0) fallbackDepth--
                return
            }
            if (fallbackDepth > 0) return
            when (localName) {
                "t" -> if (textDepth > 0) textDepth--
                "r" -> if (runDepth > 0) runDepth--
                "tc" -> if (cellDepth > 0) cellDepth--
                "tr" -> {
                    out.trimEndSpaces()
                    out.append('\n')
                }
                "tbl" -> {
                    if (tableDepth > 0) tableDepth--
                    out.trimEndSpaces()
                    out.newLineIfNeeded()
                }
                "p" -> {
                    if (tableDepth == 0) out.append('\n') else out.spaceIfNeeded()
                }
            }
        }
    }

    // --- Excel (.xlsx/.xlsm) ----------------------------------------------

    private data class SheetRef(val name: String, val relationId: String)
    private data class CellStyle(val isDate: Boolean, val hasTime: Boolean)

    private fun readXlsx(file: File): String {
        ZipFile(file).use { zip ->
            val budget = ByteBudget(MAX_PACKAGE_BYTES)
            val workbook = readWorkbook(zip, budget)
            if (workbook.sheets.isEmpty()) throw EmptyException()
            val relations = readRelations(zip, budget)
            val shared = readSharedStrings(zip, budget)
            val styles = readStyles(zip, budget)
            val out = BoundedText(MAX_TEXT_CHARS)
            var written = 0
            for ((index, sheet) in workbook.sheets.withIndex()) {
                // A missing or unparsable relationship table must not hide the
                // whole workbook: fall back to the conventional sheet path.
                val path = relations[sheet.relationId]?.let { resolveWorkbookTarget(it) }
                    ?: "xl/worksheets/sheet${index + 1}.xml"
                if (zip.getEntry(path) == null) continue
                if (workbook.sheets.size > 1) {
                    out.newLineIfNeeded()
                    out.append("===== ${sheet.name} =====\n")
                }
                zip.openBounded(path, budget).use { input ->
                    parseXml(input, SheetHandler(shared, styles, out, workbook.date1904))
                }
                written++
            }
            if (written == 0) throw EmptyException()
            return out.finish()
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
                        val value = attributes?.getValue("date1904")
                        date1904 = value == "1" || value.equals("true", ignoreCase = true)
                        return
                    }
                    if (localName != "sheet") return
                    val name = attributes?.getValue("name")?.takeIf { it.isNotBlank() } ?: "Sheet"
                    val rel = attributes?.getValue("http://schemas.openxmlformats.org/officeDocument/2006/relationships", "id")
                        ?: attributes?.getValue("r:id")
                        ?: attributes?.getValue("id")
                        ?: ""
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
                    val id = attributes?.getValue("Id") ?: return
                    val target = attributes.getValue("Target") ?: return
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
        val raw = ArrayList<Int>()
        zip.openBounded("xl/styles.xml", budget).use { input ->
            parseXml(input, object : DefaultHandler() {
                private var inCellXfs = false

                override fun startElement(uri: String?, localName: String, qName: String?, attributes: Attributes?) {
                    when (localName) {
                        "numFmt" -> {
                            val id = attributes?.getValue("numFmtId")?.toIntOrNull() ?: return
                            custom[id] = attributes?.getValue("formatCode") ?: ""
                        }
                        "cellXfs" -> inCellXfs = true
                        "xf" -> if (inCellXfs) raw.add(attributes?.getValue("numFmtId")?.toIntOrNull() ?: 0)
                    }
                }

                override fun endElement(uri: String?, localName: String, qName: String?) {
                    if (localName == "cellXfs") inCellXfs = false
                }
            })
        }
        return raw.map { id ->
            val code = custom[id]
            val date = isDateFormat(id, code)
            CellStyle(date, date && hasTimeFormat(id, code))
        }
    }

    private class SheetHandler(
        private val shared: List<String>,
        private val styles: List<CellStyle>,
        private val out: BoundedText,
        private val date1904: Boolean,
    ) : DefaultHandler() {
        private val row = TreeMap<Int, String>()
        private var nextColumn = 0
        private var currentColumn = 0
        private var currentType = ""
        private var currentStyle = -1
        private var currentValue = StringBuilder()
        private var inlineValue = StringBuilder()
        private var inValue = 0
        private var inInline = 0
        private var inInlineText = 0

        override fun startElement(uri: String?, localName: String, qName: String?, attributes: Attributes?) {
            when (localName) {
                "c" -> {
                    currentColumn = cellColumn(attributes?.getValue("r")) ?: nextColumn
                    currentType = attributes?.getValue("t") ?: ""
                    currentStyle = attributes?.getValue("s")?.toIntOrNull() ?: -1
                    currentValue.setLength(0)
                    inlineValue.setLength(0)
                }
                "v" -> inValue++
                "is" -> inInline++
                "t" -> if (inInline > 0) inInlineText++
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
                    val cellText = cellText()
                    if (cellText.isNotBlank()) row[currentColumn] = cellText.replace('\n', ' ').replace('\t', ' ')
                    nextColumn = currentColumn + 1
                    currentType = ""
                    currentStyle = -1
                    currentValue.setLength(0)
                    inlineValue.setLength(0)
                }
                "row" -> {
                    flushRow()
                    row.clear()
                    nextColumn = 0
                }
            }
        }

        private fun cellText(): String {
            val raw = currentValue.toString()
            return when (currentType) {
                "s" -> raw.toIntOrNull()?.let { shared.getOrNull(it) } ?: ""
                "inlineStr" -> inlineValue.toString().ifBlank { raw }
                "b" -> if (raw.trim() == "1") "TRUE" else if (raw.isNotBlank()) "FALSE" else ""
                "str", "e" -> raw
                else -> {
                    val style = styles.getOrNull(currentStyle)
                    if (style?.isDate == true) formatExcelDate(raw, style.hasTime, date1904) ?: raw else raw
                }
            }.trim()
        }

        private fun flushRow() {
            if (row.isEmpty()) return
            val last = row.lastKey()
            for (column in 0..last) {
                if (column > 0) out.append('\t')
                row[column]?.let { out.append(it) }
            }
            out.append('\n')
        }
    }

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
        val pattern = if (hasTime) "yyyy-MM-dd HH:mm:ss" else "yyyy-MM-dd"
        return SimpleDateFormat(pattern, Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(calendar.time)
    }

    // --- OOXML plumbing ----------------------------------------------------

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
            val allowed = budget?.let { b ->
                // One extra byte so exhaustion is detected on the next read
                // instead of failing an exactly-full final read.
                b.remaining.coerceAtMost(length.toLong() + 1).toInt()
            } ?: length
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

    private class BoundedText(private val limit: Int) {
        private val builder = StringBuilder()

        fun append(value: Char) {
            requireRoom(1)
            builder.append(value)
        }

        fun append(value: String) {
            requireRoom(value.length)
            builder.append(value)
        }

        fun append(chars: CharArray, start: Int, length: Int) {
            requireRoom(length)
            builder.append(chars, start, length)
        }

        fun newLineIfNeeded() {
            if (builder.isNotEmpty() && builder.last() != '\n') append('\n')
        }

        fun spaceIfNeeded() {
            if (builder.isNotEmpty() && !builder.last().isWhitespace()) append(' ')
        }

        fun trimEndSpaces() {
            while (builder.isNotEmpty() && (builder.last() == ' ' || builder.last() == '\t')) {
                builder.setLength(builder.length - 1)
            }
        }

        fun finish(): String {
            val text = builder.toString().trim()
            if (text.isBlank()) throw EmptyException()
            return text
        }

        private fun requireRoom(extra: Int) {
            if (builder.length + extra > limit) throw TextTooLargeException(limit)
        }
    }
}
