package com.asoraksh.hermeseditor

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Draws real PDF pages using Android's built-in [PdfRenderer] instead of
 * extracting their text or bundling a third-party PDF engine.
 *
 * The document is opened once per tab over a read-only [ParcelFileDescriptor]
 * so large files do not have to fit in the heap. Recently drawn pages sit in a
 * bounded [LruCache] so scrolling back up is instant without risking OOM.
 *
 * [PdfRenderer] allows only one open page at a time, so every render is
 * serialised behind one [ReentrantLock]. A waiting render gives up when its
 * page left the viewport or the tab closed.
 */
class PdfPages(private val file: File) : AutoCloseable {

    private val lock = ReentrantLock()

    @Volatile
    private var closed = false

    // Guarded by `lock`.
    private var descriptor: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null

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
        if (closed || index < 0 || widthPx <= 0 || (pageCount in 1..index)) return null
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
            val active = openLocked() ?: return null
            if (index >= pageCount) return null
            val page = runCatching { active.openPage(index) }.getOrNull() ?: return null
            // Explicit try/finally avoids AutoCloseable cast crashes on Android 6-10.
            val bitmap = try {
                val scale = pageScale(page.width.toFloat(), page.height.toFloat(), rotated = false, targetWidthPx = widthPx)
                val targetW = (page.width * scale).toInt().coerceAtLeast(1)
                val targetH = (page.height * scale).toInt().coerceAtLeast(1)
                val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bmp
            } catch (_: OutOfMemoryError) {
                null
            } catch (_: Exception) {
                null
            } finally {
                runCatching { page.close() }
            } ?: return null
            if (!closed && bitmap.allocationByteCount / 1024 <= CACHE_MAX_KB / 2) {
                pageCache.put(key, bitmap)
            }
            return bitmap
        } finally {
            lock.unlock()
        }
    }

    /** Caller must hold [lock]. Throws [DocumentText.DocumentReadException] when the file is unusable. */
    private fun openLocked(): PdfRenderer? {
        if (closed) return null
        renderer?.let { if (pageCount > 0) return it }
        if (!file.isFile || file.length() <= 0L) {
            throw DocumentText.EmptyException()
        }
        val pfd = try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (_: Exception) {
            throw DocumentText.UnsupportedException()
        }
        val built = try {
            PdfRenderer(pfd)
        } catch (_: SecurityException) {
            runCatching { pfd.close() }
            throw DocumentText.EncryptedException()
        } catch (_: OutOfMemoryError) {
            runCatching { pfd.close() }
            throw DocumentText.SourceTooLargeException(DocumentText.maxSourceBytes(file.name, null))
        } catch (_: Exception) {
            runCatching { pfd.close() }
            throw DocumentText.UnsupportedException()
        }
        val count = runCatching { built.pageCount }.getOrDefault(0)
        if (count <= 0) {
            runCatching { built.close() }
            runCatching { pfd.close() }
            throw DocumentText.EmptyException()
        }
        if (count > MAX_PAGES) {
            runCatching { built.close() }
            runCatching { pfd.close() }
            throw DocumentText.PageLimitException(MAX_PAGES)
        }
        descriptor = pfd
        renderer = built
        pageCount = count
        return built
    }

    /** Never blocks the caller: the renderer and file descriptor close on a worker thread. */
    override fun close() {
        closed = true
        pageCache.evictAll()
        Thread({
            lock.lock()
            try {
                val active = renderer
                val pfd = descriptor
                renderer = null
                descriptor = null
                pageCount = 0
                pageCache.evictAll()
                runCatching { active?.close() }
                runCatching { pfd?.close() }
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
    }
}
