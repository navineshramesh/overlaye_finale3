package com.example.overlaylab

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : Activity() {

    private companion object {
        const val REQ_PICK = 42
        const val REQ_NOTIF = 1
        const val MAX_IMPORT_PX = 2048
        const val THUMB_PX = 256
    }

    private lateinit var prefs: SharedPreferences

    private lateinit var tvStatus: TextView
    private lateinit var btnPermission: Button
    private lateinit var ivThumb: ImageView
    private lateinit var tvNoImage: TextView
    private lateinit var tvWidth: TextView
    private lateinit var tvHeight: TextView
    private lateinit var tvOpacity: TextView
    private lateinit var tvOpacityNote: TextView
    private lateinit var sbWidth: SeekBar
    private lateinit var sbHeight: SeekBar
    private lateinit var sbOpacity: SeekBar
    private lateinit var cbLock: CheckBox
    private lateinit var etX: EditText
    private lateinit var etY: EditText
    private lateinit var swTouchThrough: Switch
    private lateinit var swLockPosition: Switch

    // Auto-trigger controls
    private lateinit var swAutoTrigger: Switch
    private lateinit var tvAccStatus: TextView
    private lateinit var btnAccessibility: Button
    private lateinit var etTriggerText: EditText
    private lateinit var etTargetPkg: EditText
    private lateinit var etAppearDelay: EditText
    private lateinit var swHideAppExit: Switch
    private lateinit var swHideNav: Switch
    private lateinit var swDebugLog: Switch

    // True while we set widgets from code, so listeners don't write back to prefs.
    private var updatingUi = false

    // Keeps the UI in sync when the service changes X/Y/size (drag / pinch).
    // Must be a field: SharedPreferences holds listeners weakly.
    private val prefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> refreshFromPrefs() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // targetSdk 35 draws edge-to-edge, so pad the content by the system bars.
        findViewById<View>(R.id.root).setOnApplyWindowInsetsListener { v, insets ->
            @Suppress("DEPRECATION")
            v.setPadding(
                insets.systemWindowInsetLeft,
                insets.systemWindowInsetTop,
                insets.systemWindowInsetRight,
                insets.systemWindowInsetBottom
            )
            insets
        }

        prefs = OverlayPrefs.of(this)

        tvStatus = findViewById(R.id.tvStatus)
        btnPermission = findViewById(R.id.btnPermission)
        ivThumb = findViewById(R.id.ivThumb)
        tvNoImage = findViewById(R.id.tvNoImage)
        tvWidth = findViewById(R.id.tvWidth)
        tvHeight = findViewById(R.id.tvHeight)
        tvOpacity = findViewById(R.id.tvOpacity)
        tvOpacityNote = findViewById(R.id.tvOpacityNote)
        sbWidth = findViewById(R.id.sbWidth)
        sbHeight = findViewById(R.id.sbHeight)
        sbOpacity = findViewById(R.id.sbOpacity)
        cbLock = findViewById(R.id.cbLock)
        etX = findViewById(R.id.etX)
        etY = findViewById(R.id.etY)
        swTouchThrough = findViewById(R.id.swTouchThrough)
        swLockPosition = findViewById(R.id.swLockPosition)

        swAutoTrigger = findViewById(R.id.swAutoTrigger)
        tvAccStatus = findViewById(R.id.tvAccStatus)
        btnAccessibility = findViewById(R.id.btnAccessibility)
        etTriggerText = findViewById(R.id.etTriggerText)
        etTargetPkg = findViewById(R.id.etTargetPkg)
        etAppearDelay = findViewById(R.id.etAppearDelay)
        swHideAppExit = findViewById(R.id.swHideAppExit)
        swHideNav = findViewById(R.id.swHideNav)
        swDebugLog = findViewById(R.id.swDebugLog)

        sbWidth.max = OverlayPrefs.MAX_DP
        sbWidth.min = OverlayPrefs.MIN_DP
        sbHeight.max = OverlayPrefs.MAX_DP
        sbHeight.min = OverlayPrefs.MIN_DP
        sbOpacity.max = 100
        sbOpacity.min = 10

        btnPermission.setOnClickListener {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        }

        btnAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<Button>(R.id.btnSelectImage).setOnClickListener {
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "image/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }
            @Suppress("DEPRECATION")
            startActivityForResult(Intent.createChooser(intent, "Select image"), REQ_PICK)
        }

        sbWidth.onUserChange { onSizeChanged(widthChanged = true, value = it) }
        sbHeight.onUserChange { onSizeChanged(widthChanged = false, value = it) }
        sbOpacity.onUserChange {
            prefs.edit().putInt(OverlayPrefs.KEY_OPACITY_PERCENT, it).apply()
            updateLabels()
        }

        cbLock.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(OverlayPrefs.KEY_LOCK_ASPECT, checked).apply()
            if (checked) onSizeChanged(widthChanged = true, value = sbWidth.progress)
        }

        swTouchThrough.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(OverlayPrefs.KEY_TOUCH_THROUGH, checked).apply()
            updateLabels()
        }

        swLockPosition.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(OverlayPrefs.KEY_LOCK_POSITION, checked).apply()
        }

        swAutoTrigger.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(OverlayPrefs.KEY_AUTO_TRIGGER, checked).apply()
            if (checked && !isAccessibilityServiceEnabled()) {
                Toast.makeText(
                    this,
                    "Turn on the accessibility service first",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        swHideAppExit.onSwitch(OverlayPrefs.KEY_AUTO_HIDE_APP_EXIT)
        swHideNav.onSwitch(OverlayPrefs.KEY_AUTO_HIDE_NAV_CHANGE)
        swDebugLog.onSwitch(OverlayPrefs.KEY_DEBUG_LOG)

        etX.onNumberChange(OverlayPrefs.KEY_X)
        etY.onNumberChange(OverlayPrefs.KEY_Y)
        etAppearDelay.onNumberChange(OverlayPrefs.KEY_APPEAR_DELAY_MS)
        etTriggerText.onTextSaved(OverlayPrefs.KEY_TRIGGER_BUTTON_TEXT)
        etTargetPkg.onTextSaved(OverlayPrefs.KEY_TARGET_PACKAGE_FILTER)

        findViewById<Button>(R.id.btnShareLog).setOnClickListener { shareDebugLog() }
        findViewById<Button>(R.id.btnClearLog).setOnClickListener {
            TriggerAccessibilityService.clearDebugLog()
            Toast.makeText(this, "Debug log cleared", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnStart).setOnClickListener { startOverlay() }
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            stopService(Intent(this, OverlayService::class.java))
        }

        loadThumbnail()
        requestNotificationPermissionIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        refreshFromPrefs()
        refreshPermissionStatus()
        refreshAccessibilityStatus()
    }

    override fun onPause() {
        prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        super.onPause()
    }

    // ---------- Widget helpers ----------

    private fun SeekBar.onUserChange(block: (Int) -> Unit) {
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser && !updatingUi) block(progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {}
            override fun onStopTrackingTouch(seekBar: SeekBar) {}
        })
    }

    private fun Switch.onSwitch(key: String) {
        setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(key, checked).apply()
        }
    }

    // Writes only its own key, so a stale field can never overwrite a value
    // that the overlay changed by dragging.
    private fun EditText.onNumberChange(key: String) {
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (updatingUi) return
                val v = s?.toString()?.toIntOrNull() ?: return
                prefs.edit().putInt(key, v).apply()
            }
        })
    }

    // Saves the text exactly as typed (the service trims it when it uses it).
    private fun EditText.onTextSaved(key: String) {
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (updatingUi) return
                prefs.edit().putString(key, s?.toString().orEmpty()).apply()
            }
        })
    }

    private fun refreshFromPrefs() {
        updatingUi = true
        try {
            val w = prefs.getInt(OverlayPrefs.KEY_WIDTH_DP, OverlayPrefs.DEFAULT_WIDTH_DP)
                .coerceIn(OverlayPrefs.MIN_DP, OverlayPrefs.MAX_DP)
            val h = prefs.getInt(OverlayPrefs.KEY_HEIGHT_DP, OverlayPrefs.DEFAULT_HEIGHT_DP)
                .coerceIn(OverlayPrefs.MIN_DP, OverlayPrefs.MAX_DP)
            val o = prefs.getInt(OverlayPrefs.KEY_OPACITY_PERCENT, OverlayPrefs.DEFAULT_OPACITY_PERCENT)
                .coerceIn(10, 100)
            val x = prefs.getInt(OverlayPrefs.KEY_X, OverlayPrefs.DEFAULT_X)
            val y = prefs.getInt(OverlayPrefs.KEY_Y, OverlayPrefs.DEFAULT_Y)

            if (sbWidth.progress != w) sbWidth.progress = w
            if (sbHeight.progress != h) sbHeight.progress = h
            if (sbOpacity.progress != o) sbOpacity.progress = o
            if (etX.text.toString().toIntOrNull() != x) etX.setText(x.toString())
            if (etY.text.toString().toIntOrNull() != y) etY.setText(y.toString())

            val lock = prefs.getBoolean(OverlayPrefs.KEY_LOCK_ASPECT, true)
            if (cbLock.isChecked != lock) cbLock.isChecked = lock
            val tt = prefs.getBoolean(OverlayPrefs.KEY_TOUCH_THROUGH, true)
            if (swTouchThrough.isChecked != tt) swTouchThrough.isChecked = tt
            val lockPosition = prefs.getBoolean(
                OverlayPrefs.KEY_LOCK_POSITION,
                OverlayPrefs.DEFAULT_LOCK_POSITION
            )
            if (swLockPosition.isChecked != lockPosition) {
                swLockPosition.isChecked = lockPosition
            }

            val auto = prefs.getBoolean(OverlayPrefs.KEY_AUTO_TRIGGER, false)
            if (swAutoTrigger.isChecked != auto) swAutoTrigger.isChecked = auto
            val hideExit = prefs.getBoolean(
                OverlayPrefs.KEY_AUTO_HIDE_APP_EXIT, OverlayPrefs.DEFAULT_AUTO_HIDE_APP_EXIT
            )
            if (swHideAppExit.isChecked != hideExit) swHideAppExit.isChecked = hideExit
            val hideNav = prefs.getBoolean(
                OverlayPrefs.KEY_AUTO_HIDE_NAV_CHANGE, OverlayPrefs.DEFAULT_AUTO_HIDE_NAV_CHANGE
            )
            if (swHideNav.isChecked != hideNav) swHideNav.isChecked = hideNav
            val debug = prefs.getBoolean(OverlayPrefs.KEY_DEBUG_LOG, false)
            if (swDebugLog.isChecked != debug) swDebugLog.isChecked = debug

            val trigger = prefs.getString(
                OverlayPrefs.KEY_TRIGGER_BUTTON_TEXT, OverlayPrefs.DEFAULT_TRIGGER_BUTTON_TEXT
            ) ?: OverlayPrefs.DEFAULT_TRIGGER_BUTTON_TEXT
            if (etTriggerText.text.toString() != trigger) etTriggerText.setText(trigger)
            val target = prefs.getString(OverlayPrefs.KEY_TARGET_PACKAGE_FILTER, "") ?: ""
            if (etTargetPkg.text.toString() != target) etTargetPkg.setText(target)
            val delay = prefs.getInt(OverlayPrefs.KEY_APPEAR_DELAY_MS, OverlayPrefs.DEFAULT_APPEAR_DELAY_MS)
            if (etAppearDelay.text.toString().toIntOrNull() != delay) etAppearDelay.setText(delay.toString())
        } finally {
            updatingUi = false
        }
        updateLabels()
    }

    private fun updateLabels() {
        tvWidth.text = "Width: ${sbWidth.progress} dp"
        tvHeight.text = "Height: ${sbHeight.progress} dp"
        tvOpacity.text = "Opacity: ${sbOpacity.progress}%"
        tvOpacityNote.text =
            if (Build.VERSION.SDK_INT >= 31 && !isAccessibilityServiceEnabled())
                "Touch-through is on, so the image is shown fully opaque. Turn on the " +
                    "OverlayLab accessibility service for that: without it, Android 12+ " +
                    "limits a touch-through overlay to 80% opacity."
            else
                "Touch-through is on, so the image is always shown fully opaque. " +
                    "The opacity slider applies when touch-through is off."
        tvOpacityNote.visibility = if (swTouchThrough.isChecked) View.VISIBLE else View.GONE
    }

    private fun onSizeChanged(widthChanged: Boolean, value: Int) {
        val min = OverlayPrefs.MIN_DP
        val max = OverlayPrefs.MAX_DP
        var w = if (widthChanged) value else sbWidth.progress
        var h = if (widthChanged) sbHeight.progress else value

        if (cbLock.isChecked) {
            val a = prefs.getFloat(OverlayPrefs.KEY_ASPECT, 1f).coerceAtLeast(0.01f)
            if (widthChanged) {
                h = (w / a).roundToInt()
                if (h > max) { h = max; w = (h * a).roundToInt() }
                else if (h < min) { h = min; w = (h * a).roundToInt() }
            } else {
                w = (h * a).roundToInt()
                if (w > max) { w = max; h = (w / a).roundToInt() }
                else if (w < min) { w = min; h = (w / a).roundToInt() }
            }
        }
        w = w.coerceIn(min, max)
        h = h.coerceIn(min, max)

        prefs.edit()
            .putInt(OverlayPrefs.KEY_WIDTH_DP, w)
            .putInt(OverlayPrefs.KEY_HEIGHT_DP, h)
            .apply()
        refreshFromPrefs()
    }

    private fun refreshPermissionStatus() {
        val granted = Settings.canDrawOverlays(this)
        tvStatus.text = if (granted) {
            "Permission: GRANTED ✓"
        } else {
            "Permission: NOT granted ✗"
        }
        btnPermission.isEnabled = !granted
    }

    private fun refreshAccessibilityStatus() {
        tvAccStatus.text = if (isAccessibilityServiceEnabled()) {
            "Accessibility service: ENABLED ✓"
        } else {
            "Accessibility service: NOT enabled ✗"
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val me = ComponentName(this, TriggerAccessibilityService::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
    }

    private fun shareDebugLog() {
        val log = TriggerAccessibilityService.dumpDebugLog()
        if (log.isBlank()) {
            Toast.makeText(
                this,
                "Log is empty. Turn on 'Record debug log', then use the target app.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, log)
        }
        startActivity(Intent.createChooser(send, "Share debug log"))
    }

    // ---------- Image import ----------

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK && resultCode == RESULT_OK) {
            data?.data?.let { importImage(it) }
        }
    }

    /**
     * Copies the picked image into filesDir right away (downscaled to <= 2048px,
     * EXIF rotation applied, saved as PNG so transparency survives). The overlay
     * service reads that private copy, so URI permissions can never expire.
     */
    private fun importImage(uri: Uri) {
        Thread {
            try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                    throw IllegalStateException("Not a readable image")
                }

                val opts = BitmapFactory.Options().apply {
                    inSampleSize = calcSample(bounds.outWidth, bounds.outHeight, MAX_IMPORT_PX)
                }
                var bmp = contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, opts)
                } ?: throw IllegalStateException("Could not decode image")

                val orientation = runCatching {
                    contentResolver.openInputStream(uri)?.use {
                        ExifInterface(it).getAttributeInt(
                            ExifInterface.TAG_ORIENTATION,
                            ExifInterface.ORIENTATION_NORMAL
                        )
                    }
                }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

                exifMatrix(orientation)?.let { m ->
                    bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                }

                FileOutputStream(File(filesDir, OverlayPrefs.IMAGE_FILE)).use {
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
                val aspect = bmp.width.toFloat() / bmp.height.toFloat()

                prefs.edit()
                    .putFloat(OverlayPrefs.KEY_ASPECT, aspect)
                    .putLong(OverlayPrefs.KEY_IMAGE_VERSION, System.currentTimeMillis())
                    .apply()

                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    loadThumbnail()
                    if (cbLock.isChecked) onSizeChanged(widthChanged = true, value = sbWidth.progress)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Couldn't read that image", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun exifMatrix(orientation: Int): Matrix? {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
            else -> return null
        }
        return m
    }

    private fun calcSample(w: Int, h: Int, target: Int): Int {
        var sample = 1
        while (max(w, h) / sample > target) sample *= 2
        return sample
    }

    private fun loadThumbnail() {
        val file = File(filesDir, OverlayPrefs.IMAGE_FILE)
        var bmp: Bitmap? = null
        if (file.exists()) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = calcSample(bounds.outWidth, bounds.outHeight, THUMB_PX)
                }
                bmp = BitmapFactory.decodeFile(file.path, opts)
            }
        }
        ivThumb.setImageBitmap(bmp)
        tvNoImage.visibility = if (bmp == null) View.VISIBLE else View.GONE
    }

    // ---------- Start ----------

    private fun startOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Grant the overlay permission first", Toast.LENGTH_SHORT).show()
            return
        }
        if (!File(filesDir, OverlayPrefs.IMAGE_FILE).exists()) {
            Toast.makeText(this, "Select an image first", Toast.LENGTH_SHORT).show()
            return
        }
        // All settings are already saved live; starting again just re-applies them.
        val intent = Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_START)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }
}
