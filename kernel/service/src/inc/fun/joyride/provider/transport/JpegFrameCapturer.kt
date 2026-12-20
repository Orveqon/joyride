package inc.`fun`.joyride.provider.transport

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/** MediaProjection VirtualDisplay -> 1 FPS JPEG frames (max long edge 1280, raw JPEG <= maxBytes). */
internal class JpegFrameCapturer(
    private val context: Context,
    private val permission: Intent,
    private val maxBytes: Int = 48_000,
    private val onFrame: (ByteArray, Int, Int) -> Unit,
    private val onStopped: () -> Unit = {},
) : AutoCloseable {
    companion object {
        private const val TAG = "JoyrideJpeg"
        private const val MAX_LONG_EDGE = 1280
        private const val FRAME_INTERVAL_MS = 1_000L
    }

    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var width = 0
    private var height = 0
    private var lastSentAt = 0L
    private var cached: ByteArray? = null
    private var closed = false
    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (!closed) onStopped()
        }
    }
    private val tick = object : Runnable {
        override fun run() {
            if (closed) return
            val now = SystemClock.elapsedRealtime()
            val frame = cached
            if (frame != null && now - lastSentAt >= FRAME_INTERVAL_MS - 100) {
                lastSentAt = now
                onFrame(frame, width, height)
            }
            main.postDelayed(this, 250)
        }
    }
    private val imageListener = ImageReader.OnImageAvailableListener { source ->
        if (closed) return@OnImageAvailableListener
        val now = SystemClock.elapsedRealtime()
        val image = try { source.acquireLatestImage() } catch (_: Exception) { null } ?: return@OnImageAvailableListener
        try {
            if (now - lastSentAt < FRAME_INTERVAL_MS - 100) return@OnImageAvailableListener
            val jpeg = encode(image) ?: return@OnImageAvailableListener
            cached = jpeg
            lastSentAt = now
            onFrame(jpeg, width, height)
        } finally {
            runCatching { image.close() }
        }
    }

    private fun even(value: Int) = (value / 2 * 2).coerceAtLeast(2)

    private fun targetWidth(bounds: Pair<Int, Int>): Pair<Int, Int> {
        val shortSide = minOf(bounds.first, bounds.second).coerceAtLeast(1)
        val longSide = maxOf(bounds.first, bounds.second).coerceAtLeast(1)
        return if (shortSide == bounds.first) {
            val w = even((MAX_LONG_EDGE.toDouble() * shortSide / longSide).roundToInt())
            w to MAX_LONG_EDGE
        } else {
            MAX_LONG_EDGE to even((MAX_LONG_EDGE.toDouble() * shortSide / longSide).roundToInt())
        }
    }

    fun start(bounds: Pair<Int, Int>): Boolean {
        val screen = context.getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds
        val source = if (screen != null) screen.width() to screen.height() else bounds
        val (w, h) = targetWidth(source)
        return try {
            val manager = context.getSystemService(MediaProjectionManager::class.java)!!
            val mp = manager.getMediaProjection(Activity.RESULT_OK, permission) ?: return false
            mp.registerCallback(projectionCallback, main)
            projection = mp
            createDisplay(mp, w, h)
            main.postDelayed(tick, FRAME_INTERVAL_MS)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Screen JPEG capture failed: ${e.javaClass.simpleName}")
            close()
            false
        }
    }

    fun resize(bounds: Pair<Int, Int>): Boolean {
        if (closed) return false
        val (w, h) = targetWidth(bounds)
        if (w == width && h == height) return true
        val mp = projection ?: return false
        return try {
            virtualDisplay?.release()
            reader?.setOnImageAvailableListener(null, null)
            reader?.close()
            createDisplay(mp, w, h)
            cached = null
            true
        } catch (e: Exception) {
            Log.w(TAG, "Screen JPEG resize failed: ${e.javaClass.simpleName}")
            false
        }
    }

    private fun createDisplay(mp: MediaProjection, w: Int, h: Int) {
        width = w
        height = h
        val imageReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        imageReader.setOnImageAvailableListener(imageListener, main)
        reader = imageReader
        val density = context.resources.displayMetrics.densityDpi
        virtualDisplay = mp.createVirtualDisplay(
            "Joyride-screen", w, h, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader.surface, null, main,
        )
    }

    private fun encode(image: Image): ByteArray? {
        val bmp = toBitmap(image) ?: return null
        val qualities = intArrayOf(78, 65, 52, 40, 30)
        var current = bmp
        for (scalePass in 0..1) {
            val out = ByteArrayOutputStream()
            for (quality in qualities) {
                out.reset()
                if (!current.compress(Bitmap.CompressFormat.JPEG, quality, out)) return null
                if (out.size() <= maxBytes) return out.toByteArray()
            }
            if (scalePass == 0) {
                val next = Bitmap.createScaledBitmap(
                    current,
                    (current.width * 3 / 4).coerceAtLeast(2),
                    (current.height * 3 / 4).coerceAtLeast(2),
                    true,
                )
                if (current !== bmp) current.recycle()
                current = next
            }
        }
        if (current !== bmp) current.recycle()
        return null
    }

    private fun toBitmap(image: Image): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (width <= 0 || height <= 0) return null
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        if (pixelStride == 4 && rowStride == width * 4) {
            bitmap.copyPixelsFromBuffer(buffer)
            return bitmap
        }
        val bytes = ByteArray(width * height * 4)
        val row = ByteArray(width * 4)
        val sourceRow = ByteArray(rowStride.coerceAtLeast(width * 4))
        for (y in 0 until height) {
            val offset = y * rowStride
            if (offset >= buffer.limit()) break
            buffer.position(offset)
            val count = minOf(sourceRow.size, buffer.remaining())
            buffer.get(sourceRow, 0, count)
            for (x in 0 until width) {
                val src = x * pixelStride
                val dst = x * 4
                if (src + 3 < sourceRow.size) {
                    row[dst] = sourceRow[src]
                    row[dst + 1] = sourceRow[src + 1]
                    row[dst + 2] = sourceRow[src + 2]
                    row[dst + 3] = sourceRow[src + 3]
                }
            }
            System.arraycopy(row, 0, bytes, y * width * 4, row.size)
        }
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
        return bitmap
    }

    override fun close() {
        if (closed) return
        closed = true
        main.removeCallbacks(tick)
        runCatching { reader?.setOnImageAvailableListener(null, null) }
        runCatching { reader?.close() }
        reader = null
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { projection?.unregisterCallback(projectionCallback) }
        runCatching { projection?.stop() }
        projection = null
        cached = null
    }
}
