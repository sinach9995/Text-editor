package com.asoraksh.hermeseditor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfScaleTest {

    @Test
    fun fitsNormalPortraitPageToTargetWidth() {
        val scale = PdfPages.pageScale(612f, 792f, rotated = false, targetWidthPx = 1080)
        assertEquals(1080f / 612f, scale, 0.001f)
    }

    @Test
    fun swapsAxesForRotatedPages() {
        val normal = PdfPages.pageScale(612f, 792f, rotated = false, targetWidthPx = 1000)
        val rotated = PdfPages.pageScale(612f, 792f, rotated = true, targetWidthPx = 1000)
        assertEquals(1000f / 792f, rotated, 0.001f)
        assertTrue(rotated < normal)
    }

    @Test
    fun capsUltraTallPageToPixelAreaBudget() {
        val w = 612f
        val h = 10_000f
        val scale = PdfPages.pageScale(w, h, rotated = false, targetWidthPx = 2200)
        val area = (w * scale) * (h * scale)
        assertTrue("expected pixel area <= ${PdfPages.MAX_PAGE_PIXELS}, got $area", area <= PdfPages.MAX_PAGE_PIXELS * 1.01f)
    }

    @Test
    fun allowsSharperRenderWhenZoomedWhileRespectingBudget() {
        val fit = PdfPages.pageScale(612f, 792f, rotated = false, targetWidthPx = 1080)
        val zoomed = PdfPages.pageScale(612f, 792f, rotated = false, targetWidthPx = 2160)
        assertTrue(zoomed > fit)
        val area = (612f * zoomed) * (792f * zoomed)
        assertTrue("expected pixel area <= ${PdfPages.MAX_PAGE_PIXELS}, got $area", area <= PdfPages.MAX_PAGE_PIXELS * 1.01f)
    }
}
