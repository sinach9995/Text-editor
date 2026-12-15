package com.asoraksh.hermeseditor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** JVM coverage for the OOXML half of DocumentText; PDF needs the Android runtime. */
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
        val error = runCatching { DocumentText.extract(file, "bomb.docx", null) }.exceptionOrNull()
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
            val error = runCatching { DocumentText.extract(file, "bomb.docx", null) }.exceptionOrNull()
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
        assertEquals("send <!DOCTYPE here", DocumentText.extract(file, "notes.docx", null))
    }

    @Test
    fun extractsWordParagraphsAndTableCells() {
        val file = zip(
            "word/document.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body>
                    <w:p><w:r><w:t>Hello</w:t></w:r></w:p>
                    <w:p><w:r><w:t>World</w:t></w:r></w:p>
                    <w:tbl>
                      <w:tr><w:tc><w:p><w:r><w:t>A</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>B</w:t></w:r></w:p></w:tc></w:tr>
                    </w:tbl>
                  </w:body>
                </w:document>
            """.trimIndent()
        )
        val text = DocumentText.extract(file, "notes.docx", null)
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        assertEquals(listOf("Hello", "World", "A\tB"), lines)
    }

    @Test
    fun extractsExcelSharedStringsAndNumbers() {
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
                  <sheetData>
                    <row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="inlineStr"><is><t>Inline</t></is></c></row>
                    <row r="2"><c r="A2"><v>42</v></c></row>
                  </sheetData>
                </worksheet>
            """.trimIndent()
        )
        assertEquals("Hello\tInline\n42", DocumentText.extract(file, "sheet.xlsx", null))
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
