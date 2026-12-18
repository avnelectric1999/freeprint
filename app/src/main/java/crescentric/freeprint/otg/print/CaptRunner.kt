package crescentric.freeprint.otg.print

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import crescentric.freeprint.otg.CaptCompressor
import crescentric.freeprint.otg.CaptSession
import kotlin.math.min

/**
 * Canon LBP6000/LBP6018 CAPT print path. Uses the same SheetComposer as the IPP path, so scaling,
 * page layout, n-up, margins and preview geometry remain shared. CAPT receives 1-bit HiSCOA bands.
 *
 * The 595-byte A4 raster line and 160-row band size follow the GPL-3.0 captdriver-lbp6000 driver.
 */
object CaptRunner {
    private const val BAND_ROWS = 160
    private const val CANCELLED = JobRunner.CANCELLED

    fun run(
        source: PageSource,
        options: PrintOptions,
        session: CaptSession,
        copies: Int = 1,
        sheets: List<Int>? = null,
        rotate180: Boolean = false,
        cancelled: () -> Boolean = { false },
        paused: () -> Boolean = { false },
        progress: (Int, Int) -> Unit = { _, _ -> },
    ): String? {
        if (source.pageCount == 0) return "The document has no pages."
        val paper = options.paper
        if (paper.widthPt <= 0 || paper.widthPt > (paper.widthPx + 7) / 8)
            return "The selected paper dimensions are not valid for the CAPT raster."
        session.beginJob()?.let { error ->
            session.cancelJob()
            return error
        }

        val bitmap = Bitmap.createBitmap(paper.widthPx, BAND_ROWS, Bitmap.Config.ARGB_8888)
        val turned = if (rotate180) Bitmap.createBitmap(paper.widthPx, BAND_ROWS, Bitmap.Config.ARGB_8888) else null
        val composer = SheetComposer(source, options, 1f, BAND_ROWS)
        try {
            val order = sheets ?: (0 until composer.sheetCount).toList()
            val total = order.size * copies
            var position = 0
            for (copy in 0 until copies) {
                for (sheet in order) {
                    while (position > 0 && paused() && !cancelled()) Thread.sleep(150)
                    if (cancelled()) {
                        session.cancelJob()?.let { return it }
                        return CANCELLED
                    }
                    position++
                    progress(position, total)
                    session.beginPage(paper)?.let { return it }

                    val halftone = Halftone(paper.widthPx)
                    var top = 0
                    while (top < paper.heightPx) {
                        if (cancelled()) {
                            session.cancelJob()?.let { return it }
                            return CANCELLED
                        }
                        val rows = min(BAND_ROWS, paper.heightPx - top)
                        val renderTop = if (turned == null) top else paper.heightPx - top - rows
                        val renderTarget = if (turned == null) bitmap else bitmap
                        composer.renderRows(sheet, renderTop, rows, renderTarget)
                        val band = if (turned == null) bitmap else rotateHalfTurn(bitmap, turned, rows)

                        val pixels = IntArray(paper.widthPx * rows)
                        band.getPixels(pixels, 0, paper.widthPx, 0, 0, paper.widthPx, rows)

                        val fullStride = (paper.widthPx + 7) / 8
                        val fullRaster = ByteArray(fullStride * rows)
                        halftone.convert(pixels, rows, fullRaster, 0, fullStride)

                        // The reference driver centers/crops cupsBytesPerLine to PageSize[0] bytes.
                        val lineSize = paper.widthPt
                        val crop = (fullStride - lineSize) / 2
                        val cropped = ByteArray(lineSize * rows)
                        for (row in 0 until rows) {
                            System.arraycopy(
                                fullRaster, row * fullStride + crop,
                                cropped, row * lineSize, lineSize,
                            )
                        }

                        val compressed = CaptCompressor.nativeCompress(
                            cropped, lineSize, rows, top + rows >= paper.heightPx,
                        ) ?: return "HiSCOA compression failed at sheet $sheet, row $top."
                        session.sendBand(compressed)?.let { return it }
                        top += rows
                    }
                    session.finishPage()?.let { return it }
                }
            }
            return session.endJob()
        } finally {
            // If a transfer or status check failed mid-job, try to close the CAPT job cleanly.
            session.cancelJob()
            composer.close()
            bitmap.recycle()
            turned?.recycle()
        }
    }

    /** Mirrors the IPP runner's half-turn strip logic for short-edge duplex backs. */
    private fun rotateHalfTurn(from: Bitmap, to: Bitmap, rows: Int): Bitmap {
        val canvas = Canvas(to)
        canvas.drawColor(Color.WHITE)
        canvas.save()
        canvas.rotate(180f, from.width / 2f, rows / 2f)
        canvas.drawBitmap(from, 0f, 0f, null)
        canvas.restore()
        return to
    }
}
