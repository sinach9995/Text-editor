package com.asoraksh.hermeseditor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * JVM coverage for the OOXML half of DocumentText; PDF needs the Android runtime.
 *
 * The reader hands the document back as structure (styled runs, tables, cells),
 * because a document tab draws the file instead of showing extracted text.
 */
class DocumentTextTest {

    @Test
    fun recognisesFormatsByExtensionAndMime() {
        assertEquals(DocumentText.Format.DOCX, DocumentText.format("notes.DOCX", null))
        assertEquals(DocumentText.Format.XLSX, DocumentText.format("sheet.xlsx", null))
        assertEquals(DocumentText.Format.PDF, DocumentText.format(null, "application/pdf"))
        assertEquals(DocumentText.Format.IMAGE, DocumentText.format("photo.png", null))
        assertEquals(DocumentText.Format.IMAGE, DocumentText.format(null, "image/jpeg"))
        assertEquals(DocumentText.Format.TEXT, DocumentText.format("readme.md", null))
        assertEquals(DocumentText.Format.TEXT, DocumentText.format("README", null))
        assertEquals(DocumentText.Format.TEXT, DocumentText.format(null, "application/octet-stream"))
        assertEquals(DocumentText.Format.UNSUPPORTED, DocumentText.format("old.doc", null))
        assertTrue(DocumentText.isRichDocument("a.pdf", null))
        assertEquals("Invoice.pdf", DocumentText.cacheName("Invoice", "application/pdf"))
        assertEquals("photo.jpg", DocumentText.cacheName("photo", "image/jpeg"))
        assertEquals(DocumentText.MAX_PDF_SOURCE_BYTES, DocumentText.maxSourceBytes("big.pdf", null))
    }

    @Test
    fun eachDocumentFormatGetsItsOwnPreview() {
        assertEquals(DocumentText.View.PDF, DocumentText.view("a.pdf", null))
        assertEquals(DocumentText.View.WORD, DocumentText.view("a.docx", null))
        assertEquals(DocumentText.View.SHEET, DocumentText.view("a.xlsx", null))
        assertEquals(DocumentText.View.IMAGE, DocumentText.view("a.heic", null))
        // Plain text has no preview: it opens in the editor as text, and that is
        // the only format allowed to do so.
        assertNull(DocumentText.view("notes.txt", null))
        assertNull(DocumentText.view("old.doc", null))
    }

    @Test
    fun rejectsDoctypeBeforeParsing() {
        val file = zip(
            "word/document.xml" to """
                <?xml version="1.0"?>
                <!DOCTYPE lolz [<!ENTITY lol "lol"><!ENTITY lol2 "&lol;&lol;&lol;&lol;">]>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body><w:p><w:r><w:t>&lol2;</w:t></w:r></w:p></w:body>
                </w:document>
            """.trimIndent()
        )
        val error = runCatching { DocumentText.readContent(file, "bomb.docx", null) }.exceptionOrNull()
        assertTrue(error is DocumentText.UnsupportedException)
    }

    @Test
    fun rejectsDoctypeInUtf16AndBehindPrologPadding() {
        val prolog = """<?xml version="1.0" encoding="UTF-16"?>""" + "\n" +
            "<!-- a comment long enough to push the declaration past any small window -->\n" +
            """<!DOCTYPE lolz [<!ENTITY lol "lol">]>"""
        val body = prolog + """
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body><w:p><w:r><w:t>&lol;</w:t></w:r></w:p></w:body>
            </w:document>
        """.trimIndent()
        for (bytes in listOf(body.toByteArray(Charsets.UTF_16LE), body.toByteArray(Charsets.UTF_16BE))) {
            val file = zipBytes("word/document.xml" to bytes)
            val error = runCatching { DocumentText.readContent(file, "bomb.docx", null) }.exceptionOrNull()
            assertTrue(error is DocumentText.UnsupportedException)
        }
    }

    @Test
    fun keepsTextContainingDoctypeLookingWords() {
        val file = zip(
            "word/document.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body><w:p><w:r><w:t>send &lt;!DOCTYPE here</w:t></w:r></w:p></w:body>
                </w:document>
            """.trimIndent()
        )
        val content = DocumentText.readContent(file, "notes.docx", null) as DocumentText.Content.Word
        assertEquals("send <!DOCTYPE here", content.blocks.text())
    }

    @Test
    fun readsWordAsStyledRunsAParagraphAndATable() {
        val file = zip(
            "word/document.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body>
                    <w:p>
                      <w:pPr><w:pStyle w:val="Heading1"/><w:jc w:val="center"/></w:pPr>
                      <w:r><w:rPr><w:b/><w:i/><w:sz w:val="48"/></w:rPr><w:t>Title run</w:t></w:r>
                      <w:r><w:t xml:space="preserve"> plain run</w:t></w:r>
                    </w:p>
                    <w:p><w:pPr><w:numPr><w:ilvl w:val="0"/></w:numPr></w:pPr><w:r><w:t>First bullet</w:t></w:r></w:p>
                    <w:tbl>
                      <w:tr><w:tc><w:p><w:r><w:t>A</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>B</w:t></w:r></w:p></w:tc></w:tr>
                    </w:tbl>
                  </w:body>
                </w:document>
            """.trimIndent()
        )
        val content = DocumentText.readContent(file, "notes.docx", null) as DocumentText.Content.Word

        // The runs stay apart, with their own formatting, instead of collapsing
        // into one string.
        val heading = content.blocks[0] as DocumentText.Block.Paragraph
        assertEquals(DocumentText.ParagraphStyle.HEADING, heading.style)
        assertEquals(DocumentText.Align.CENTER, heading.align)
        assertEquals(2, heading.spans.size)
        assertTrue(heading.spans[0].bold)
        assertTrue(heading.spans[0].italic)
        assertEquals(24f, heading.spans[0].sizePt, 0.01f)
        assertEquals("Title run", heading.spans[0].text)
        assertEquals(" plain run", heading.spans[1].text)

        val bullet = content.blocks[1] as DocumentText.Block.Paragraph
        assertTrue(bullet.bullet)

        val table = content.blocks[2] as DocumentText.Block.Table
        assertEquals(1, table.rows.size)
        assertEquals(listOf("A", "B"), table.rows[0].map { row -> row.joinToString("") { it.text } })
    }

    @Test
    fun readsExcelAsCellsWithNumbersKeptNumeric() {
        val file = zip(
            "xl/workbook.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
                          xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                  <sheets><sheet name="Data" sheetId="1" r:id="rId1"/></sheets>
                </workbook>
            """.trimIndent(),
            "xl/_rels/workbook.xml.rels" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="worksheet" Target="worksheets/sheet1.xml"/>
                </Relationships>
            """.trimIndent(),
            "xl/sharedStrings.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <si><t>Hello</t></si>
                </sst>
            """.trimIndent(),
            "xl/worksheets/sheet1.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <cols><col min="1" max="1" width="18.5"/></cols>
                  <sheetData>
                    <row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="inlineStr"><is><t>Inline</t></is></c></row>
                    <row r="2"><c r="B2"><v>42</v></c></row>
                  </sheetData>
                </worksheet>
            """.trimIndent()
        )
        val content = DocumentText.readContent(file, "sheet.xlsx", null) as DocumentText.Content.Book

        assertEquals(1, content.sheets.size)
        val sheet = content.sheets[0]
        assertEquals("Data", sheet.name)
        assertEquals("Hello", sheet.rows[0][0].text)
        assertEquals("Inline", sheet.rows[0][1].text)
        // A gap keeps its column: B2 must not slide into A2.
        assertEquals("", sheet.rows[1][0].text)
        assertEquals("42", sheet.rows[1][1].text)
        assertTrue(sheet.rows[1][1].numeric)
        assertEquals(18.5f, sheet.columnWidths[0], 0.01f)
    }

    @Test
    fun ignoresFallbackTabInTableAndPreservesNestedParagraphStyle() {
        val file = zip(
            "word/document.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
                            xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006">
                  <w:body>
                    <w:p>
                      <w:pPr><w:pStyle w:val="Heading1"/><w:jc w:val="center"/></w:pPr>
                      <w:r><w:t>Outer</w:t></w:r>
                      <w:r><w:txbxContent><w:p><w:pPr><w:jc w:val="right"/></w:pPr><w:r><w:t>Inner</w:t></w:r></w:p></w:txbxContent></w:r>
                    </w:p>
                    <w:tbl>
                      <w:tr>
                        <w:trPr><w:tblHeader/></w:trPr>
                        <w:tc><w:p><w:r><w:t>H1</w:t></w:r><mc:Fallback><w:r><w:tab/></w:r></mc:Fallback></w:p></w:tc>
                      </w:tr>
                      <w:tr>
                        <w:tc><w:p><w:r><w:t>V1</w:t></w:r></w:p></w:tc>
                      </w:tr>
                    </w:tbl>
                  </w:body>
                </w:document>
            """.trimIndent()
        )
        val content = DocumentText.readContent(file, "nested.docx", null) as DocumentText.Content.Word
        val p = content.blocks[0] as DocumentText.Block.Paragraph
        assertEquals(DocumentText.ParagraphStyle.HEADING, p.style)
        assertEquals(DocumentText.Align.CENTER, p.align)
        assertEquals("Outer\nInner", p.spans.joinToString("") { it.text })

        val table = content.blocks[1] as DocumentText.Block.Table
        assertEquals(1, table.headerRows)
        assertEquals("H1", table.rows[0][0].joinToString("") { it.text })
    }

    @Test
    fun readsWordNumberedListRtlStrikeMonoAndHyperlink() {
        val file = zip(
            "word/numbering.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <w:numbering xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:abstractNum w:abstractNumId="1">
                    <w:lvl w:ilvl="0"><w:numFmt w:val="decimal"/></w:lvl>
                  </w:abstractNum>
                  <w:num w:numId="7"><w:abstractNumId w:val="1"/></w:num>
                </w:numbering>
            """.trimIndent(),
            "word/_rels/document.xml.rels" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rLink1" Target="https://example.com" TargetMode="External"/>
                </Relationships>
            """.trimIndent(),
            "word/document.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
                            xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                  <w:body>
                    <w:p>
                      <w:pPr><w:numPr><w:ilvl w:val="0"/><w:numId w:val="7"/></w:numPr></w:pPr>
                      <w:r><w:rPr><w:strike/><w:rFonts w:ascii="Consolas"/></w:rPr><w:t>First</w:t></w:r>
                    </w:p>
                    <w:p>
                      <w:pPr><w:bidi/><w:numPr><w:ilvl w:val="0"/><w:numId w:val="7"/></w:numPr></w:pPr>
                      <w:hyperlink r:id="rLink1"><w:r><w:t>سلام</w:t></w:r></w:hyperlink>
                    </w:p>
                    <w:p><w:r><w:br w:type="page"/></w:r></w:p>
                    <w:p><w:r><w:t>After break</w:t></w:r></w:p>
                  </w:body>
                </w:document>
            """.trimIndent()
        )
        val content = DocumentText.readContent(file, "rich.docx", null) as DocumentText.Content.Word
        val first = content.blocks[0] as DocumentText.Block.Paragraph
        assertEquals("1.", first.listMarker)
        assertTrue(first.spans[0].strike)
        assertTrue(first.spans[0].mono)

        val second = content.blocks[1] as DocumentText.Block.Paragraph
        assertEquals("2.", second.listMarker)
        assertTrue(second.rtl)
        assertEquals("https://example.com", second.spans[0].url)

        assertEquals(DocumentText.Block.Divider, content.blocks[2])
        assertEquals("After break", (content.blocks[3] as DocumentText.Block.Paragraph).spans[0].text)
    }

    @Test
    fun formatsExcelDatesFor1900And1904Workbooks() {
        fun book(date1904: Boolean, serial: String) = zip(
            "xl/workbook.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
                          xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                  <workbookPr date1904="${if (date1904) "1" else "0"}"/>
                  <sheets><sheet name="Dates" sheetId="1" r:id="rId1"/></sheets>
                </workbook>
            """.trimIndent(),
            "xl/_rels/workbook.xml.rels" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="worksheet" Target="worksheets/sheet1.xml"/>
                </Relationships>
            """.trimIndent(),
            "xl/styles.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <fonts count="1"><font/></fonts>
                  <cellXfs count="1"><xf numFmtId="14" fontId="0"/></cellXfs>
                </styleSheet>
            """.trimIndent(),
            "xl/worksheets/sheet1.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <sheetData><row r="1"><c r="A1" s="0"><v>$serial</v></c></row></sheetData>
                </worksheet>
            """.trimIndent()
        )

        val d1900 = DocumentText.readContent(book(false, "45292"), "d1900.xlsx", null) as DocumentText.Content.Book
        assertEquals("2024-01-01", d1900.sheets[0].rows[0][0].text)

        val d1904 = DocumentText.readContent(book(true, "0"), "d1904.xlsx", null) as DocumentText.Content.Book
        assertEquals("1904-01-01", d1904.sheets[0].rows[0][0].text)
    }

    private fun List<DocumentText.Block>.text(): String = joinToString("\n") { block ->
        when (block) {
            is DocumentText.Block.Paragraph -> block.spans.joinToString("") { it.text }
            is DocumentText.Block.Table -> block.rows.joinToString("\n") { row ->
                row.joinToString("\t") { cell -> cell.joinToString("") { it.text } }
            }
            DocumentText.Block.Divider -> "---"
        }
    }

    private fun zip(vararg entries: Pair<String, String>): File =
        zipBytes(*entries.map { (name, content) -> name to content.toByteArray(Charsets.UTF_8) }.toTypedArray())

    private fun zipBytes(vararg entries: Pair<String, ByteArray>): File {
        val file = File.createTempFile("hermes-doc-test-", ".zip")
        file.deleteOnExit()
        ZipOutputStream(file.outputStream()).use { out ->
            for ((name, content) in entries) {
                out.putNextEntry(ZipEntry(name))
                out.write(content)
                out.closeEntry()
            }
        }
        return file
    }
}
