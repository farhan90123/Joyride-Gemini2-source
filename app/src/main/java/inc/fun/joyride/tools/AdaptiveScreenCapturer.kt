package inc.`fun`.joyride.tools

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

data class CapturedFrame(
    val timestampMs: Long,
    val width: Int,
    val height: Int,
    val jpegBytes: ByteArray,
    val dHash: Long,
    val packageName: String = ""
)

/**
 * Pure perceptual 64-bit difference hash helper (testable on JVM).
 */
object FrameHasher {
    /** Compare two 64-bit dHashes using Hamming distance (0 = identical, 64 = completely different). */
    fun hammingDistance(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    /** True when the screen changed meaningfully enough to warrant a new Gemini upload. */
    fun hasMeaningfulChange(previous: Long?, current: Long, threshold: Int = 5): Boolean {
        if (previous == null) return true
        return hammingDistance(previous, current) >= threshold
    }

    /** Compute 64-bit dHash from a 9x8 grayscale luminance array. */
    fun dHashFrom9x8(luma: IntArray): Long {
        require(luma.size == 72) { "Expected 9x8 = 72 luminance samples" }
        var hash = 0L
        var bit = 0
        for (y in 0 until 8) {
            val row = y * 9
            for (x in 0 until 8) {
                if (luma[row + x] > luma[row + x + 1]) {
                    hash = hash or (1L shl bit)
                }
                bit++
            }
        }
        return hash
    }
}

/**
 * Adaptive MediaProjection screen capturer using ImageReader.
 *
 * Replaces continuous WebRTC H.264 streaming to OpenAI with mobile-optimized
 * adaptive frame sampling, local dHash change detection, JPEG compression,
 * and a bounded rolling history buffer for action verification.
 */
class AdaptiveScreenCapturer(
    private val context: Context,
    private val projectionData: Intent,
    private val screenWidth: Int,
    private val screenHeight: Int,
    private val maxLongEdge: Int = 960,
    private val jpegQuality: Int = 72,
    private val maxHistory: Int = 6,
    private val onProjectionStopped: () -> Unit = {}
) : AutoCloseable {

    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private val latest = AtomicReference<CapturedFrame?>(null)
    private val historyLock = Any()
    private val history = ArrayDeque<CapturedFrame>()
    @Volatile private var lastCaptureMs = 0L
    @Volatile var minIntervalMs = 800L

    private val captureSize: Pair<Int, Int> = run {
        val longEdge = maxOf(screenWidth, screenHeight)
        val scale = if (longEdge > maxLongEdge) maxLongEdge.toFloat() / longEdge else 1f
        val w = ((screenWidth * scale).toInt() / 2 * 2).coerceAtLeast(240)
        val h = ((screenHeight * scale).toInt() / 2 * 2).coerceAtLeast(240)
        w to h
    }

    fun start(densityDpi: Int = context.resources.displayMetrics.densityDpi) {
        val mgr = context.getSystemService(MediaProjectionManager::class.java)
            ?: error("MediaProjectionManager unavailable")
        val proj = mgr.getMediaProjection(android.app.Activity.RESULT_OK, projectionData)
            ?: error("Could not obtain MediaProjection")
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                onProjectionStopped()
            }
        }, main)
        projection = proj

        val reader = ImageReader.newInstance(captureSize.first, captureSize.second, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = proj.createVirtualDisplay(
            "JoyrideGeminiScreen",
            captureSize.first,
            captureSize.second,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            main
        )
    }

    /** Capture a fresh frame right now (or return latest if called within minIntervalMs unless forced). */
    fun captureFrame(force: Boolean = false, packageName: String = ""): CapturedFrame? {
        val now = System.currentTimeMillis()
        if (!force && now - lastCaptureMs < minIntervalMs) {
            latest.get()?.let { return it }
        }
        val reader = imageReader ?: return latest.get()
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return latest.get()
        return image.use { img ->
            val plane = img.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * img.width
            val bitmapWidth = img.width + rowPadding / pixelStride
            val raw = Bitmap.createBitmap(bitmapWidth, img.height, Bitmap.Config.ARGB_8888)
            raw.copyPixelsFromBuffer(buffer)
            val cropped = if (bitmapWidth != img.width) {
                Bitmap.createBitmap(raw, 0, 0, img.width, img.height).also { raw.recycle() }
            } else raw

            try {
                val hash = computeDHash(cropped)
                val out = ByteArrayOutputStream()
                cropped.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
                val frame = CapturedFrame(
                    timestampMs = now,
                    width = cropped.width,
                    height = cropped.height,
                    jpegBytes = out.toByteArray(),
                    dHash = hash,
                    packageName = packageName
                )
                lastCaptureMs = now
                latest.set(frame)
                synchronized(historyLock) {
                    val prev = history.lastOrNull()
                    if (prev == null || FrameHasher.hasMeaningfulChange(prev.dHash, frame.dHash, 3)) {
                        history.addLast(frame)
                        while (history.size > maxHistory) history.removeFirst()
                    }
                }
                frame
            } finally {
                cropped.recycle()
            }
        }
    }

    fun latestFrame(): CapturedFrame? = latest.get()

    fun recentHistory(): List<CapturedFrame> = synchronized(historyLock) { history.toList() }

    private fun computeDHash(bitmap: Bitmap): Long {
        val scaled = Bitmap.createScaledBitmap(bitmap, 9, 8, true)
        return try {
            val luma = IntArray(72)
            var idx = 0
            for (y in 0 until 8) {
                for (x in 0 until 9) {
                    val c = scaled.getPixel(x, y)
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    luma[idx++] = (r * 30 + g * 59 + b * 11) / 100
                }
            }
            FrameHasher.dHashFrom9x8(luma)
        } finally {
            scaled.recycle()
        }
    }

    override fun close() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { projection?.stop() }
        projection = null
        latest.set(null)
        synchronized(historyLock) { history.clear() }
    }
}
