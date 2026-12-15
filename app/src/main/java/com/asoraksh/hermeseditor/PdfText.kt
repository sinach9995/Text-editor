package com.asoraksh.hermeseditor

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File
import java.io.IOException

/** Text-only PDF reader. Scanned pages have no text layer and report [DocumentText.EmptyException]. */
object PdfText {

    @Volatile
    private var tempDir: File? = null

    fun initialize(context: Context) {
        PDFBoxResourceLoader.init(context.applicationContext)
        tempDir = context.applicationContext.cacheDir
    }

    fun extract(file: File, maxChars: Int, maxPages: Int): String {
        // Rich PDFs are parsed on a low-RAM phone. Keep parsed streams on disk
        // instead of holding the whole document in the heap.
        val settings = MemoryUsageSetting.setupTempFileOnly().also { usage ->
            tempDir?.let { usage.setTempDir(it) }
        }
        val document = try {
            PDDocument.load(file, settings)
        } catch (_: InvalidPasswordException) {
            throw DocumentText.EncryptedException()
        } catch (_: IOException) {
            throw DocumentText.UnsupportedException()
        }
        document.use {
            val pageCount = it.numberOfPages
            if (pageCount <= 0) throw DocumentText.EmptyException()
            if (pageCount > maxPages) throw DocumentText.PageLimitException(maxPages)
            val out = StringBuilder()
            val stripper = PDFTextStripper().apply { sortByPosition = true }
            for (page in 1..pageCount) {
                stripper.startPage = page
                stripper.endPage = page
                val text = stripper.getText(it).trim()
                if (text.isEmpty()) continue
                if (out.length + text.length + 2 > maxChars) throw DocumentText.TextTooLargeException(maxChars)
                if (out.isNotEmpty()) out.append("\n\n")
                out.append(text)
            }
            if (out.isBlank()) throw DocumentText.EmptyException()
            return out.toString()
        }
    }
}
