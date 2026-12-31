package com.tvbox.app.data

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.tvbox.app.domain.MarqueeAdMatcher
import com.tvbox.app.domain.TopStripTextLine
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Smart top-marquee detection: capture the top strip of the video surface,
 * OCR it locally with the bundled ML Kit Chinese model (nothing leaves the
 * device), and match gambling-marquee features. Any capture/OCR failure
 * (DRM black frames, surface not ready) silently returns null.
 */
internal class TopAdMaskDetector {
    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    /** Returns (topPercent, bottomPercent) marquee hits; either may be null. */
    suspend fun detectOnce(playerView: View): Pair<Int?, Int?> {
        val surface = findSurfaceView(playerView) ?: return null to null
        if (surface.width <= 0 || surface.height <= 0) return null to null
        val frame = capture(surface) ?: return null to null
        return try {
            val stripHeight = (frame.height * TOP_STRIP_FRACTION).toInt().coerceAtLeast(1)
            val topStrip = Bitmap.createBitmap(frame, 0, 0, frame.width, stripHeight)
            val bottomStrip = Bitmap.createBitmap(
                frame, 0, frame.height - stripHeight, frame.width, stripHeight,
            )
            val top = ocrLines(topStrip)?.let { lines ->
                MarqueeAdMatcher.evaluate(lines.map { (text, box, w, h) ->
                    TopStripTextLine(text, box.bottom * 100f / h * TOP_STRIP_FRACTION,
                        box.width() / w.toFloat())
                })
            }
            val bottom = ocrLines(bottomStrip)?.let { lines ->
                MarqueeAdMatcher.evaluateBottom(lines.map { (text, box, w, h) ->
                    // bottomPercent carries the line top edge as % of frame height.
                    TopStripTextLine(
                        text,
                        (1f - TOP_STRIP_FRACTION) * 100f + box.top * 100f / h * TOP_STRIP_FRACTION,
                        box.width() / w.toFloat(),
                    )
                })
            }
            top to bottom
        } catch (_: Exception) {
            null to null
        } finally {
            frame.recycle()
        }
    }

    private data class OcrLine(
        val text: String,
        val box: android.graphics.Rect,
        val width: Int,
        val height: Int,
    )

    private suspend fun ocrLines(strip: Bitmap): List<OcrLine>? {
        val scaled = if (strip.width > MAX_OCR_WIDTH) {
            Bitmap.createScaledBitmap(
                strip, MAX_OCR_WIDTH,
                (strip.height * MAX_OCR_WIDTH / strip.width).coerceAtLeast(1), true,
            )
        } else strip
        val text = recognize(scaled) ?: return null
        return text.textBlocks.flatMap { block ->
            block.lines.mapNotNull { line ->
                val box = line.boundingBox ?: return@mapNotNull null
                OcrLine(line.text, box, scaled.width, scaled.height)
            }
        }
    }

    fun close() {
        runCatching { recognizer.close() }
    }

    private suspend fun recognize(bitmap: Bitmap) = suspendCancellableCoroutine { cont ->
        recognizer.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { if (cont.isActive) cont.resume(it) }
            .addOnFailureListener { if (cont.isActive) cont.resume(null) }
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
        const val TOP_STRIP_FRACTION = 0.15f
        const val MAX_OCR_WIDTH = 1280
    }
}
