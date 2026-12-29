package com.asoraksh.hermeseditor

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.rendering.PDFRenderer
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Draws real PDF pages instead of extracting their text.
 *
 * The document is opened once per tab and kept on disk
 * ([MemoryUsageSetting.setupTempFileOnly]) so a 150 MB file does not have to
 * fit in the heap. Recently drawn pages sit in a bounded [LruCache] so
 * scrolling back up is instant without risking out-of-memory errors.
 *
 * [PDFRenderer] is not thread-safe and caches a bitmap internally, so every
 * render is serialised behind one [ReentrantLock]. A waiting render gives up
 * when its page left the viewport or the tab closed, instead of queueing a
 * multi-second draw that nobody will see.
 */
class PdfPages(private val file: File) : AutoCloseable {

    private val lock = ReentrantLock()

    @Volatile
    private var closed = false

    // Guarded by `lock`.
    private var document: PDDocument? = null
    private var renderer: PDFRenderer? = null

    private val pageCache = object : LruCache<String, Bitmap>(CACHE_MAX_KB) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.allocationByteCount / 1024).coerceAtLeast(1)
    }

    @Volatile
    var pageCount: Int = 0
        private set

    private fun cacheKey(index: Int, widthPx: Int): String {
        val bucket = ((widthPx + 31) / 64).coerceAtLeast(1) * 64
        return "$index@$bucket"
    }

    /** Returns an already-rendered page bitmap for [index] at roughly [widthPx], or null. */
    fun cached(index: Int, widthPx: Int): Bitmap? {
        if (closed || index < 0) return null
        return pageCache.get(cacheKey(index, widthPx))
    }

    /** Opens the document and reports the page count; 0 once the tab is closed. */
    fun prepare(): Int {
        if (closed) return 0
        lock.lock()
        try {
            if (closed) return 0
            openLocked()
            return pageCount
        } finally {
            lock.unlock()
        }
    }

    /**
     * Renders page [index] (0-based) at [widthPx] wide.
     *
     * Returns null when the page cannot be drawn, when the tab was closed, or
     * when [isActive] reports the caller is no longer interested.
     */
    fun render(index: Int, widthPx: Int, isActive: () -> Boolean = { true }): Bitmap? {
        if (closed || index < 0 || (pageCount in 1..index)) return null
        val key = cacheKey(index, widthPx)
        pageCache.get(key)?.let { return it }
        // A short try-lock loop keeps a cancelled page from blocking the one
        // that is actually on screen.
        while (!lock.tryLock(LOCK_WAIT_MS, TimeUnit.MILLISECONDS)) {
            if (closed || !isActive()) return null
        }
        try {
            if (closed || !isActive()) return null
            pageCache.get(key)?.let { return it }
            val pages = openLocked() ?: return null
            if (index >= pageCount) return null
            val active = renderer ?: return null
            val page = runCatching { pages.getPage(index) }.getOrNull() ?: return null
            val bitmap = runCatching { active.renderImage(index, scaleFor(page, widthPx)) }.getOrNull()
                ?: return null
            if (!closed && bitmap.allocationByteCount / 1024 <= CACHE_MAX_KB / 2) {
                pageCache.put(key, bitmap)
            }
            return bitmap
        } finally {
            lock.unlock()
        }
    }

    /**
     * A 72 dpi page is the PDF's own point size, so scaling it to the view keeps
     * the text legible without allocating a huge bitmap. A rotated page swaps
     * its axes, and the pixel-area ceiling stops a very tall or wide page from
     * exhausting the heap.
     */
    private fun scaleFor(page: PDPage, widthPx: Int): Float {
        val box = page.cropBox
        val rotated = page.rotation == 90 || page.rotation == 270
        return pageScale(box.width, box.height, rotated, widthPx)
    }

    /** Caller must hold [lock]. Throws [DocumentText.DocumentReadException] when the file is unusable. */
    private fun openLocked(): PDDocument? {
        if (closed) return null
        document?.let { if (pageCount > 0) return it }
        ensureResources()
        val settings = MemoryUsageSetting.setupTempFileOnly().also { usage ->
            tempDir()?.let { usage.setTempDir(it) }
        }
        val loaded = try {
            PDDocument.load(file, settings)
        } catch (_: InvalidPasswordException) {
            throw DocumentText.EncryptedException()
        } catch (_: OutOfMemoryError) {
            throw DocumentText.SourceTooLargeException(DocumentText.maxSourceBytes(file.name, null))
        } catch (_: Exception) {
            throw DocumentText.UnsupportedException()
        }
        val count = runCatching { loaded.numberOfPages }.getOrDefault(0)
        if (count <= 0) {
            runCatching { loaded.close() }
            throw DocumentText.EmptyException()
        }
        if (count > MAX_PAGES) {
            runCatching { loaded.close() }
            throw DocumentText.PageLimitException(MAX_PAGES)
        }
        // Build every field before publishing the document, so a reader that
        // sees a non-null document also sees a usable renderer and page count.
        val built = PDFRenderer(loaded).also { it.setSubsamplingAllowed(true) }
        renderer = built
        pageCount = count
        document = loaded
        return loaded
    }

    /** Never blocks the caller: the document is released on a worker thread. */
    override fun close() {
        closed = true
        pageCache.evictAll()
        // document.close() deletes PDFBox scratch files, which can take a while
        // on a large file; closing on the frame thread would freeze the UI.
        Thread({
            lock.lock()
            try {
                val pages = document
                document = null
                renderer = null
                pageCount = 0
                pageCache.evictAll()
                runCatching { pages?.close() }
            } finally {
                lock.unlock()
            }
        }, "pdf-close").apply { isDaemon = true }.start()
    }

    companion object {
        /** A thousand pages is far past what anyone scrolls; it bounds the parse. */
        const val MAX_PAGES: Int = 1000

        /** ~3.6 MP per page: about 14 MB as ARGB_8888, sharp when zoomed without blowing heap. */
        const val MAX_PAGE_PIXELS: Int = 3_600_000

        /** Bounded LRU cache across recently viewed pages (~24 MB max). */
        private const val CACHE_MAX_KB: Int = 24 * 1024

        private const val LOCK_WAIT_MS = 60L

        /**
         * Pure scale helper covered by JVM unit tests: fits [targetWidthPx]
         * while guaranteeing `(w * scale) * (h * scale) <= maxPixels`.
         */
        internal fun pageScale(
            rawWidthPt: Float,
            rawHeightPt: Float,
            rotated: Boolean,
            targetWidthPx: Int,
            maxPixels: Int = MAX_PAGE_PIXELS,
        ): Float {
            val w = (if (rotated) rawHeightPt else rawWidthPt).takeIf { it > 0f } ?: 612f
            val h = (if (rotated) rawWidthPt else rawHeightPt).takeIf { it > 0f } ?: 792f
            val byWidth = targetWidthPx.toFloat() / w
            val byArea = sqrt(maxPixels.toFloat() / max(1f, w * h))
            return minOf(byWidth, byArea).coerceIn(0.25f, 4.0f)
        }

        @Volatile
        private var appContext: Context? = null

        /** Cheap: only remembers the context. The resources are unpacked on the first page. */
        fun initialize(context: Context) {
            appContext = context.applicationContext
        }

        private fun tempDir(): File? = appContext?.cacheDir

        /** Unpacks the PDFBox resources once; runs under [lock], i.e. off the main thread. */
        private fun ensureResources() {
            val context = appContext ?: return
            if (resourcesReady) return
            synchronized(PdfPages::class.java) {
                if (resourcesReady) return
                PDFBoxResourceLoader.init(context)
                resourcesReady = true
            }
        }

        @Volatile
        private var resourcesReady = false
    }
}
