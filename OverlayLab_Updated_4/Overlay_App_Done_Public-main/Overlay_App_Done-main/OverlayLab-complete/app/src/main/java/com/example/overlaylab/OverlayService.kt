
package com.example.overlaylab

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class OverlayService : Service() {

    companion object {
        const val ACTION_START = "com.example.overlaylab.START"
        const val ACTION_STOP = "com.example.overlaylab.STOP"

        const val EXTRA_TRIGGER_PKG = "trigger_pkg"

        private const val CHANNEL_ID = "overlay_channel"
        private const val NOTIF_ID = 1001

        @Volatile
        var isRunning = false

        @Volatile
        var triggeredBy: String? = null

        @Volatile
        private var current: OverlayService? = null

        /** Takes the overlay off screen immediately (call on the main thread). */
        fun removeOverlayNow() {
            current?.removeOverlayView()
        }
    }

    private lateinit var windowManager: WindowManager
    private lateinit var prefs: SharedPreferences

    private var overlayView: ImageView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    // True when the overlay window was created through the accessibility service
    // (TYPE_ACCESSIBILITY_OVERLAY). Such windows are "trusted" by Android: they can be
    // fully opaque and still let touches pass through to the app underneath.
    private var trustedWindow = false
    private var appliedFormat = PixelFormat.TRANSLUCENT

    private val mainHandler = Handler(Looper.getMainLooper())
    private var applyPosted = false

    private val visualPreferenceKeys = setOf(
        OverlayPrefs.KEY_X,
        OverlayPrefs.KEY_Y,
        OverlayPrefs.KEY_WIDTH_DP,
        OverlayPrefs.KEY_HEIGHT_DP,
        OverlayPrefs.KEY_OPACITY_PERCENT,
        OverlayPrefs.KEY_LOCK_ASPECT,
        OverlayPrefs.KEY_ASPECT,
        OverlayPrefs.KEY_TOUCH_THROUGH,
        OverlayPrefs.KEY_LOCK_POSITION,
        OverlayPrefs.KEY_IMAGE_VERSION
    )

    private val applyPreferencesRunnable = Runnable {
        applyPosted = false
        if (overlayView != null) applyFromPrefs()
    }

    // Drag state
    private var startX = 0
    private var startY = 0
    private var touchStartX = 0f
    private var touchStartY = 0f
    private var dragging = false

    private val prefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key != null && key in visualPreferenceKeys && overlayView != null) {
                // Coalesce bursts of slider/preference writes into one main-thread update.
                if (!applyPosted) {
                    applyPosted = true
                    mainHandler.post(applyPreferencesRunnable)
                }
            }
        }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()

        isRunning = true
        current = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        prefs = OverlayPrefs.of(this)
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)

        createNotificationChannel()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        // A new accessibility trigger can update the package on an already-running service.
        triggeredBy = intent?.getStringExtra(EXTRA_TRIGGER_PKG)

        // Must happen promptly after startForegroundService().
        enterForeground()

        // The accessibility overlay needs no "draw over other apps" permission.
        if (TriggerAccessibilityService.instance == null && !Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        applyFromPrefs()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        triggeredBy = null

        mainHandler.removeCallbacks(applyPreferencesRunnable)
        applyPosted = false

        prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)

        removeOverlayView()
        if (current === this) current = null

        super.onDestroy()
    }

    fun removeOverlayView() {
        overlayView?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {
            }
            view.setImageDrawable(null)
        }

        overlayView = null
        layoutParams = null

        // The decoded bitmap lives in OverlayBitmapCache so the next show is instant.
        trustedWindow = false
    }

    // -------------------------------------------------------------------------
    // Overlay window
    // -------------------------------------------------------------------------

    private fun windowFlags(touchThrough: Boolean): Int {
        var flags =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

        if (touchThrough) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }

        return flags
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()

    /**
     * Reads current settings and updates the existing overlay window in place.
     * Touch-through changes only update LayoutParams flags; the window is not removed
     * and re-added, avoiding SurfaceFlinger/window recreation flicker.
     *
     * Whenever touches are allowed through (touch-through mode, or any automatic
     * trigger) the image is shown fully opaque; the opacity slider applies only when
     * touch-through is off.
     */
    private fun applyFromPrefs() {
        if (!File(filesDir, OverlayPrefs.IMAGE_FILE).exists()) {
            stopSelf()
            return
        }

        // Automatically triggered overlays must never intercept touches or move.
        val autoTriggered = triggeredBy != null
        val configuredTouchThrough =
            prefs.getBoolean(OverlayPrefs.KEY_TOUCH_THROUGH, true)
        val lockPosition = prefs.getBoolean(
            OverlayPrefs.KEY_LOCK_POSITION,
            OverlayPrefs.DEFAULT_LOCK_POSITION
        )
        val touchThrough = autoTriggered || configuredTouchThrough
        val allowDragging = !autoTriggered && !configuredTouchThrough && !lockPosition

        val widthPx = OverlayPrefs.widthPx(this, prefs)
        val heightPx = OverlayPrefs.heightPx(this, prefs)

        val sliderPercent = prefs.getInt(
            OverlayPrefs.KEY_OPACITY_PERCENT,
            OverlayPrefs.DEFAULT_OPACITY_PERCENT
        ).coerceIn(10, 100)

        // Touch allowed => fully opaque image, whatever the slider says.
        val opacityPercent = if (touchThrough) 100 else sliderPercent
        val fullyOpaque = opacityPercent >= 99
        val imageVersion = prefs.getLong(OverlayPrefs.KEY_IMAGE_VERSION, 0L)

        // Choose the window type once, when the overlay window is first created.
        if (layoutParams == null) {
            val host = TriggerAccessibilityService.instance
            trustedWindow = host != null
            if (host != null) windowManager = host.overlayWindowManager()
        }

        var windowAlpha = if (fullyOpaque) 1.0f else opacityPercent / 100f

        // Fallback only (accessibility service not running): on Android 12+ a normal
        // overlay above 80% opacity blocks touches to the app underneath, so cap it.
        if (touchThrough && !trustedWindow && Build.VERSION.SDK_INT >= 31) {
            windowAlpha = min(windowAlpha, 0.8f)
        }

        val params = layoutParams ?: WindowManager.LayoutParams(
            widthPx,
            heightPx,
            if (trustedWindow) {
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            } else {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            },
            windowFlags(touchThrough),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }.also {
            layoutParams = it
        }

        params.width = widthPx
        params.height = heightPx
        params.x = prefs.getInt(OverlayPrefs.KEY_X, OverlayPrefs.DEFAULT_X)
        params.y = prefs.getInt(OverlayPrefs.KEY_Y, OverlayPrefs.DEFAULT_Y)
        params.flags = windowFlags(touchThrough)
        params.alpha = windowAlpha

        try {
            val existing = overlayView

            // Normally a cache hit: the accessibility service pre-decodes the image.
            val bitmap = OverlayBitmapCache.obtain(
                this,
                imageVersion,
                widthPx,
                heightPx,
                fullyOpaque
            )

            if (bitmap == null) {
                stopSelf()
                return
            }

            // OPAQUE is safe only for a fully opaque window showing an image with no alpha.
            val newFormat =
                if (windowAlpha >= 0.999f && !bitmap.hasAlpha()) {
                    PixelFormat.OPAQUE
                } else {
                    PixelFormat.TRANSLUCENT
                }
            params.format = newFormat

            if (existing == null) {
                val view = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.FIT_XY
                    alpha = 1.0f
                }

                view.setImageBitmap(bitmap)
                view.setOnTouchListener(if (allowDragging) touchListener else null)

                windowManager.addView(view, params)
                overlayView = view
            } else {
                val shown = (existing.drawable as? BitmapDrawable)?.bitmap
                if (shown !== bitmap) existing.setImageBitmap(bitmap)

                // Keep the child view fully opaque. Overall opacity belongs to the window.
                existing.alpha = 1.0f
                existing.setOnTouchListener(if (allowDragging) touchListener else null)

                if (appliedFormat != newFormat) {
                    // Pixel format is a window-creation attribute on some Android builds.
                    windowManager.removeView(existing)
                    windowManager.addView(existing, params)
                } else {
                    windowManager.updateViewLayout(existing, params)
                }
            }

            appliedFormat = newFormat
        } catch (_: Exception) {
            stopSelf()
        }
    }

    // -------------------------------------------------------------------------
    // Drag and pinch (active only when touch-through mode is OFF)
    // -------------------------------------------------------------------------

    private val scaleDetector by lazy {
        ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val params = layoutParams ?: return false
                    val view = overlayView ?: return false

                    val minPx = dp(OverlayPrefs.MIN_DP).toFloat()
                    val maxPx = dp(OverlayPrefs.MAX_DP).toFloat()

                    val lowerFactor = max(
                        minPx / params.width,
                        minPx / params.height
                    )

                    val upperFactor = min(
                        maxPx / params.width,
                        maxPx / params.height
                    )

                    if (lowerFactor > upperFactor) return false

                    val factor = detector.scaleFactor.coerceIn(
                        lowerFactor,
                        upperFactor
                    )

                    params.width = (params.width * factor).roundToInt()
                    params.height = (params.height * factor).roundToInt()

                    try {
                        windowManager.updateViewLayout(view, params)
                    } catch (_: Exception) {
                    }

                    return true
                }
            }
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private val touchListener = View.OnTouchListener { view, event ->
        scaleDetector.onTouchEvent(event)

        val params = layoutParams ?: return@OnTouchListener false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = params.x
                startY = params.y
                touchStartX = event.rawX
                touchStartY = event.rawY
                dragging = true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                dragging = false
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragging &&
                    event.pointerCount == 1 &&
                    !scaleDetector.isInProgress
                ) {
                    params.x = startX + (event.rawX - touchStartX).toInt()
                    params.y = startY + (event.rawY - touchStartY).toInt()

                    try {
                        windowManager.updateViewLayout(view, params)
                    } catch (_: Exception) {
                    }
                }
            }

            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                saveGeometry()
                view.performClick()
            }
        }

        true
    }

    /** Persists position and size so the settings UI and next start use the same geometry. */
    private fun saveGeometry() {
        val params = layoutParams ?: return
        val density = resources.displayMetrics.density

        prefs.edit()
            .putInt(OverlayPrefs.KEY_X, params.x)
            .putInt(OverlayPrefs.KEY_Y, params.y)
            .putInt(
                OverlayPrefs.KEY_WIDTH_DP,
                (params.width / density)
                    .roundToInt()
                    .coerceIn(OverlayPrefs.MIN_DP, OverlayPrefs.MAX_DP)
            )
            .putInt(
                OverlayPrefs.KEY_HEIGHT_DP,
                (params.height / density)
                    .roundToInt()
                    .coerceIn(OverlayPrefs.MIN_DP, OverlayPrefs.MAX_DP)
            )
            .apply()
    }

    // -------------------------------------------------------------------------
    // Foreground notification
    // -------------------------------------------------------------------------

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Overlay service",
            NotificationManager.IMPORTANCE_LOW
        )

        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(channel)
    }

    private fun enterForeground() {
        val notification = buildNotification()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(
                this,
                android.R.drawable.ic_menu_close_clear_cancel
            ),
            "Stop Overlay",
            stopIntent
        ).build()

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Overlay is running")
            .setContentText("Tap 'Stop Overlay' to remove it")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(stopAction)
            .build()
    }
}
