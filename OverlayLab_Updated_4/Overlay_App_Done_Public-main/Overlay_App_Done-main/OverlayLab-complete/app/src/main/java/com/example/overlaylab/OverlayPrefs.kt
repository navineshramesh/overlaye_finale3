
package com.example.overlaylab

import android.content.Context
import android.content.SharedPreferences
import android.util.TypedValue

/** Single place for every SharedPreferences key and default used by the app. */
object OverlayPrefs {
    const val FILE = "overlay_prefs"
    const val IMAGE_FILE = "overlay_image.png"

    // Overlay appearance and position
    const val KEY_X = "x"
    const val KEY_Y = "y"
    const val KEY_WIDTH_DP = "width_dp"
    const val KEY_HEIGHT_DP = "height_dp"
    const val KEY_OPACITY_PERCENT = "opacity_pct"
    const val KEY_LOCK_ASPECT = "lock_aspect"
    const val KEY_ASPECT = "aspect"
    const val KEY_TOUCH_THROUGH = "touch_through"
    const val KEY_LOCK_POSITION = "lock_position"
    const val KEY_IMAGE_VERSION = "image_version"

    // Auto-trigger
    const val KEY_AUTO_TRIGGER = "auto_trigger"
    const val KEY_TRIGGER_BUTTON_TEXT = "trigger_text"
    const val KEY_TARGET_PACKAGE_FILTER = "target_pkg"
    const val KEY_APPEAR_DELAY_MS = "appear_delay_ms"
    const val KEY_AUTO_HIDE_APP_EXIT = "auto_hide_app_exit"
    const val KEY_AUTO_HIDE_NAV_CHANGE = "auto_hide_nav_change"
    const val KEY_DEBUG_LOG = "debug_log"
    const val KEY_PREFS_VERSION = "prefs_version"

    const val DEFAULT_X = 200
    const val DEFAULT_Y = 600
    const val DEFAULT_WIDTH_DP = 200
    const val DEFAULT_HEIGHT_DP = 200
    const val DEFAULT_OPACITY_PERCENT = 100
    const val DEFAULT_LOCK_POSITION = true
    const val DEFAULT_TRIGGER_BUTTON_TEXT = "Sides"
    const val DEFAULT_APPEAR_DELAY_MS = 0
    const val DEFAULT_AUTO_HIDE_APP_EXIT = true
    const val DEFAULT_AUTO_HIDE_NAV_CHANGE = true

    const val MIN_DP = 20
    const val MAX_DP = 600
    const val MAX_APPEAR_DELAY_MS = 5000

    private const val CURRENT_PREFS_VERSION = 2

    fun of(context: Context): SharedPreferences {
        val prefs = context.applicationContext.getSharedPreferences(
            FILE,
            Context.MODE_PRIVATE
        )
        migrate(prefs)
        return prefs
    }

    /** v2: the overlay now appears instantly, so older saved delays are reset to 0 once. */
    private fun migrate(prefs: SharedPreferences) {
        if (prefs.getInt(KEY_PREFS_VERSION, 0) >= CURRENT_PREFS_VERSION) return
        prefs.edit()
            .putInt(KEY_APPEAR_DELAY_MS, 0)
            .putInt(KEY_PREFS_VERSION, CURRENT_PREFS_VERSION)
            .apply()
    }

    private fun dpToPx(context: Context, dp: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            context.resources.displayMetrics
        ).toInt().coerceAtLeast(1)

    /** Overlay width in pixels, exactly as the overlay window will use it. */
    fun widthPx(context: Context, prefs: SharedPreferences): Int =
        dpToPx(
            context,
            prefs.getInt(KEY_WIDTH_DP, DEFAULT_WIDTH_DP).coerceIn(MIN_DP, MAX_DP)
        )

    /** Overlay height in pixels, exactly as the overlay window will use it. */
    fun heightPx(context: Context, prefs: SharedPreferences): Int =
        dpToPx(
            context,
            prefs.getInt(KEY_HEIGHT_DP, DEFAULT_HEIGHT_DP).coerceIn(MIN_DP, MAX_DP)
        )
}
