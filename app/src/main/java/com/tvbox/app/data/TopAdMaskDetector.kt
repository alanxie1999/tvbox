package com.tvbox.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import com.tvbox.app.domain.MarqueeAdMatcher
import com.tvbox.app.domain.TopStripTextLine
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Smart marquee detection: capture the top/bottom strips of the video
 * surface and OCR them locally with the on-demand downloaded Tesseract
 * model (nothing leaves the device). Returns null hits when the model is
 * not downloaded yet or capture/OCR fails (DRM black frames, surface not
 * ready).
 */
internal class TopAdMaskDetector(private val context: Context) {

    /** Returns (topPercent, bottomPercent) marquee hits; either may be null. */
    suspend fun detectOnce(playerView: View): Pair<Int?, Int?> {
        val recognize = OcrModelManager.engineOrNull(context) ?: return null to null
        val surface = findSurfaceView(playerView) ?: return null to null
        if (surface.width <= 0 || surface.height <= 0) return null to null
        val frame = capture(surface) ?: return null to null
        return try {
            val stripHeight = (frame.height * STRIP_FRACTION).toInt().coerceAtLeast(1)
            val topStrip = Bitmap.createBitmap(frame, 0, 0, frame.width, stripHeight)
            val bottomStrip = Bitmap.createBitmap(
                frame, 0, frame.height - stripHeight, frame.width, stripHeight,
            )
            withContext(Dispatchers.Default) {
                val top = ocrLines(recognize, topStrip)?.let { lines ->
                    MarqueeAdMatcher.evaluate(lines.map { line ->
                        TopStripTextLine(
                            line.text,
                            line.bottom * 100f / topStrip.height * STRIP_FRACTION,
                            (line.right - line.left) / topStrip.width.toFloat(),
                        )
                    })
                }
                val bottom = ocrLines(recognize, bottomStrip)?.let { lines ->
                    MarqueeAdMatcher.evaluateBottom(lines.map { line ->
                        // bottomPercent carries the line top edge as % of frame height.
                        TopStripTextLine(
                            line.text,
                            (1f - STRIP_FRACTION) * 100f +
                                line.top * 100f / bottomStrip.height * STRIP_FRACTION,
                            (line.right - line.left) / bottomStrip.width.toFloat(),
                        )
                    })
                }
                top to bottom
            }
        } catch (_: Exception) {
            null to null
        } finally {
            frame.recycle()
        }
    }

    private fun ocrLines(
        recognize: (Bitmap) -> List<OcrLine>,
        strip: Bitmap,
    ): List<OcrLine>? {
        val prepared = prepare(strip)
        val scale = strip.width.toFloat() / prepared.width
        val lines = runCatching { recognize(prepared) }.getOrNull() ?: return null
        if (scale == 1f) return lines
        return lines.map { line ->
            line.copy(
                left = (line.left * scale).toInt(),
                top = (line.top * scale).toInt(),
                right = (line.right * scale).toInt(),
                bottom = (line.bottom * scale).toInt(),
            )
        }
    }

    /** Grayscale + contrast helps Tesseract on white marquee text over video. */
    private fun prepare(strip: Bitmap): Bitmap {
        val width = strip.width.coerceAtMost(MAX_OCR_WIDTH)
        val height = (strip.height * width / strip.width).coerceAtLeast(1)
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val paint = Paint().apply {
            colorFilter = ColorMatrixColorFilter(
                ColorMatrix().apply {
                    setSaturation(0f)
                    postConcat(
                        ColorMatrix(
                            floatArrayOf(
                                1.6f, 0f, 0f, 0f, -60f,
                                0f, 1.6f, 0f, 0f, -60f,
                                0f, 0f, 1.6f, 0f, -60f,
                                0f, 0f, 0f, 1f, 0f,
                            ),
                        ),
                    )
                },
            )
        }
        Canvas(out).drawBitmap(
            strip,
            android.graphics.Rect(0, 0, strip.width, strip.height),
            android.graphics.Rect(0, 0, width, height),
            paint,
        )
        return out
    }

    fun close() {
        // Engine is owned by OcrModelManager and reused across playbacks.
    }

    private suspend fun capture(surface: SurfaceView): Bitmap? =
        suspendCancellableCoroutine { cont ->
            val bitmap = Bitmap.createBitmap(surface.width, surface.height, Bitmap.Config.ARGB_8888)
            try {
                PixelCopy.request(
                    surface, bitmap,
                    { result ->
                        if (cont.isActive) {
                            cont.resume(if (result == PixelCopy.SUCCESS) bitmap else null)
                        }
                    },
                    Handler(Looper.getMainLooper()),
                )
            } catch (_: Exception) {
                if (cont.isActive) cont.resume(null)
            }
        }

    private fun findSurfaceView(view: View): SurfaceView? {
        if (view is SurfaceView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findSurfaceView(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private companion object {
        const val STRIP_FRACTION = 0.15f
        const val MAX_OCR_WIDTH = 1280
    }
}
