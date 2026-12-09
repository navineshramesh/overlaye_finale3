package com.example.overlaylab

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.io.File
import java.util.concurrent.Executors

/**
 * Process-wide cache for the decoded overlay image.
 *
 * The accessibility service pre-decodes the image in the background, so when a trigger
 * fires the overlay only has to attach an already-decoded bitmap. Nothing here is ever
 * recycled explicitly; a replaced bitmap is simply garbage-collected, so a view that is
 * still drawing an old bitmap can never hit a "recycled bitmap" crash.
 */
object OverlayBitmapCache {

    private val lock = Any()
    private val executor = Executors.newSingleThreadExecutor()

    private var boundsVersion = -1L
    private var sourceWidth = 0
    private var sourceHeight = 0

    private var bitmap: Bitmap? = null
    private var bitmapVersion = -1L
    private var bitmapSample = 0
    private var bitmapOpaque = false

    /**
     * Returns the decoded image for these settings, decoding it only if the cached copy
     * is for a different image, a different downsample step, or a different opaque mode.
     */
    fun obtain(
        context: Context,
        version: Long,
        requestedWidthPx: Int,
        requestedHeightPx: Int,
        opaqueMode: Boolean
    ): Bitmap? = synchronized(lock) {
        val file = File(context.applicationContext.filesDir, OverlayPrefs.IMAGE_FILE)
        if (!file.exists()) return@synchronized null

        if (boundsVersion != version) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@synchronized null
            sourceWidth = bounds.outWidth
            sourceHeight = bounds.outHeight
            boundsVersion = version
        }

        val sample = calculateInSampleSize(
            sourceWidth,
            sourceHeight,
            requestedWidthPx.coerceAtLeast(1),
            requestedHeightPx.coerceAtLeast(1)
        )

        val current = bitmap
        if (current != null &&
            !current.isRecycled &&
            bitmapVersion == version &&
            bitmapSample == sample &&
            bitmapOpaque == opaqueMode
        ) {
            return@synchronized current
        }

        val decodedOrNull: Bitmap? = try {
            decode(file, sample, opaqueMode)
        } catch (_: OutOfMemoryError) {
            null
        }
        val decoded = decodedOrNull ?: return@synchronized null

        bitmap = decoded
        bitmapVersion = version
        bitmapSample = sample
        bitmapOpaque = opaqueMode
        decoded
    }

    /**
     * Decodes the image for an automatic (touch-through, fully opaque) overlay on a
     * background thread. Safe to call as often as needed; a cache hit returns at once.
     */
    fun preloadForAutoTrigger(context: Context) {
        val app = context.applicationContext
        executor.execute {
            try {
                val prefs = OverlayPrefs.of(app)
                obtain(
                    app,
                    prefs.getLong(OverlayPrefs.KEY_IMAGE_VERSION, 0L),
                    OverlayPrefs.widthPx(app, prefs),
                    OverlayPrefs.heightPx(app, prefs),
                    opaqueMode = true
                )
            } catch (_: Throwable) {
                // Preloading is only an optimisation; the overlay decodes on demand if needed.
            }
        }
    }

    private fun decode(file: File, sample: Int, opaqueMode: Boolean): Bitmap? {
        val options = BitmapFactory.Options().apply {
            inJustDecodeBounds = false
            inSampleSize = sample
            inPreferredConfig = if (opaqueMode) {
                Bitmap.Config.RGB_565
            } else {
                Bitmap.Config.ARGB_8888
            }
            inDither = true
        }

        val source = BitmapFactory.decodeFile(file.absolutePath, options) ?: return null

        // RGB_565 has no alpha channel. Flatten transparent pixels over black so the
        // bitmap can be attached to a fully opaque window.
        if (!opaqueMode || source.config == Bitmap.Config.RGB_565) return source

        val flattened = Bitmap.createBitmap(
            source.width,
            source.height,
            Bitmap.Config.RGB_565
        )
        val canvas = Canvas(flattened)
        canvas.drawColor(Color.BLACK)
        canvas.drawBitmap(
            source,
            0f,
            0f,
            Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        )
        return flattened
    }

    private fun calculateInSampleSize(
        sourceWidth: Int,
        sourceHeight: Int,
        requestedWidth: Int,
        requestedHeight: Int
    ): Int {
        var sampleSize = 1
        val halfWidth = sourceWidth / 2
        val halfHeight = sourceHeight / 2

        while (
            halfWidth / sampleSize >= requestedWidth &&
            halfHeight / sampleSize >= requestedHeight
        ) {
            sampleSize *= 2
        }

        return sampleSize.coerceAtLeast(1)
    }
}
