// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.capture

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings.Secure
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import androidx.core.content.FileProvider
import helium314.keyboard.latin.R
import helium314.keyboard.latin.database.ClipboardDao
import helium314.keyboard.latin.utils.ChecksumCalculator
import helium314.keyboard.latin.utils.Log
import helium314.keyboard.latin.utils.prefs
import java.io.File
import kotlin.math.abs

enum class CaptureServiceState {
    DISABLED,
    ENABLED_NOT_BOUND,
    BOUND
}

/**
 * Accessibility service that shows the right edge handle and captures a screen region to the
 * clipboard, as a PNG file or as OCR text.
 *
 * The captures are stored in the keyboard's clipboard history, not in a history of their own.
 */
class CaptureService : AccessibilityService() {

    private lateinit var windowManager: WindowManager
    private lateinit var clipboardManager: ClipboardManager
    private val handler = Handler(Looper.getMainLooper())
    private val density by lazy { resources.displayMetrics.density }

    private var handle: HandleView? = null
    private var captureView: CaptureOverlay? = null
    private var textView: TextOverlay? = null
    private var panel: HistoryPanel? = null
    private var textBitmap: Bitmap? = null
    private var busy = false

    private val prefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            handle?.refreshColors()
        }

    private var prefsObserver: FileObserver? = null

    private var handleParams: WindowManager.LayoutParams? = null
    private var handleRotation = Surface.ROTATION_0
    private var gestureDownX = 0f
    private var gestureDownY = 0f
    private var gestureBaseOffset = 0
    private var gestureRotation = Surface.ROTATION_0
    private var gestureDragging = false
    private var gestureHandled = false
    private var dragArm: Runnable? = null
    private var displayListener: DisplayManager.DisplayListener? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        clipboardManager = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        prefs().registerOnSharedPreferenceChangeListener(prefsListener)
        startPrefsObserver()
        registerDisplayRotationListener()
        showHandle()
    }

    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        prefs().unregisterOnSharedPreferenceChangeListener(prefsListener)
        prefsObserver?.stopWatching()
        prefsObserver = null
        displayListener?.let {
            (getSystemService(DisplayManager::class.java))?.unregisterDisplayListener(it)
        }
        displayListener = null
        dragArm?.let { handler.removeCallbacks(it) }
        removeOverlays()
        removeHandle()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyHandleRotation(currentDisplayRotation())
    }

    private fun currentDisplayRotation(): Int =
        getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation
            ?: Surface.ROTATION_0

    private fun registerDisplayRotationListener() {
        val manager = getSystemService(DisplayManager::class.java) ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) applyHandleRotation(currentDisplayRotation())
            }
        }
        manager.registerDisplayListener(listener, handler)
        displayListener = listener
    }

    private fun portraitOffset(
        rotation: Int,
        params: WindowManager.LayoutParams
    ): Int = when (rotation) {
        Surface.ROTATION_90 -> params.x
        Surface.ROTATION_270 -> -params.x
        Surface.ROTATION_180 -> -params.y
        else -> params.y
    }

    private fun layoutHandle(params: WindowManager.LayoutParams, rotation: Int, portraitY: Int) {
        val thickness = dp(12f)
        val length = dp(96f)
        when (rotation) {
            Surface.ROTATION_90 -> {
                params.width = length
                params.height = thickness
                params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                params.x = portraitY
                params.y = 0
            }
            Surface.ROTATION_270 -> {
                params.width = length
                params.height = thickness
                params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                params.x = -portraitY
                params.y = 0
            }
            Surface.ROTATION_180 -> {
                params.width = thickness
                params.height = length
                params.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                params.x = 0
                params.y = -portraitY
            }
            else -> {
                params.width = thickness
                params.height = length
                params.gravity = Gravity.END or Gravity.CENTER_VERTICAL
                params.x = 0
                params.y = portraitY
            }
        }
    }

    private fun applyHandleRotation(rotation: Int) {
        val params = handleParams ?: return
        if (rotation == handleRotation) return
        val portraitY = portraitOffset(handleRotation, params)
        handleRotation = rotation
        layoutHandle(params, rotation, portraitY)
        cancelGesture()
        handle?.let {
            it.edgeRotation = rotation
            runCatching { windowManager.updateViewLayout(it, params) }
        }
    }

    private fun cancelGesture() {
        dragArm?.let { handler.removeCallbacks(it) }
        gestureDragging = false
        handle?.active = false
    }

    private fun startPrefsObserver() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val protectedContext = createDeviceProtectedStorageContext() ?: return
        val baseDir = protectedContext.filesDir.parentFile ?: return
        val dir = File(baseDir, "shared_prefs")
        val fileName = packageName + "_preferences.xml"
        val observer = object : FileObserver(dir.absolutePath, MODIFY or CLOSE_WRITE or MOVED_TO) {
            override fun onEvent(event: Int, path: String?) {
                if (path == fileName) handler.post { handle?.refreshColors() }
            }
        }
        observer.startWatching()
        prefsObserver = observer
    }

    private fun showHandle() {
        if (handle != null) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP_MR1) {
            toast(R.string.screen_clip_needs_android_11)
            return
        }
        val tab = HandleView(this)
        val rotation = currentDisplayRotation()

        val params = WindowManager.LayoutParams(
            dp(12f),
            dp(96f),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        layoutHandle(params, rotation, 0)
        handleRotation = rotation
        handleParams = params
        tab.edgeRotation = rotation

        val armDrag = Runnable {
            gestureDragging = true
            tab.active = true
        }
        dragArm = armDrag

        tab.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val now = currentDisplayRotation()
                    if (now != handleRotation) applyHandleRotation(now)
                    gestureRotation = handleRotation
                    gestureDownX = event.rawX
                    gestureDownY = event.rawY
                    gestureBaseOffset = if (
                        gestureRotation == Surface.ROTATION_90 || gestureRotation == Surface.ROTATION_270
                    ) params.x else params.y
                    gestureDragging = false
                    gestureHandled = false
                    handler.postDelayed(armDrag, CapturePrefs.dragHoldMs(this).toLong())
                }

                MotionEvent.ACTION_MOVE -> {
                    if (currentDisplayRotation() != gestureRotation) {
                        cancelGesture()
                    } else {
                        val dxScreen = event.rawX - gestureDownX
                        val dyScreen = event.rawY - gestureDownY
                        val inward = when (gestureRotation) {
                            Surface.ROTATION_90 -> dyScreen
                            Surface.ROTATION_270 -> -dyScreen
                            Surface.ROTATION_180 -> dxScreen
                            else -> -dxScreen
                        }
                        val along = when (gestureRotation) {
                            Surface.ROTATION_90, Surface.ROTATION_270 -> dxScreen
                            Surface.ROTATION_180 -> -dyScreen
                            else -> dyScreen
                        }
                        if (!gestureDragging && !gestureHandled && inward > dp(24f) && inward > 2 * abs(along)) {
                            gestureHandled = true
                            handler.removeCallbacks(armDrag)
                            openPanel()
                        } else if (gestureDragging) {
                            val horizontal = gestureRotation == Surface.ROTATION_90 ||
                                gestureRotation == Surface.ROTATION_270
                            val limit = (((if (horizontal) resources.displayMetrics.widthPixels
                                else resources.displayMetrics.heightPixels) -
                                (if (horizontal) params.width else params.height)) / 2).coerceAtLeast(0)
                            val offset = (gestureBaseOffset + along).toInt().coerceIn(-limit, limit)
                            if (horizontal) params.x = offset else params.y = offset
                            windowManager.updateViewLayout(view, params)
                        }
                    }
                }

                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(armDrag)
                    if (currentDisplayRotation() == gestureRotation && !gestureDragging && !gestureHandled) {
                        tab.performClick()
                        openPanel()
                    }
                    gestureDragging = false
                    tab.active = false
                }

                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(armDrag)
                    gestureDragging = false
                    tab.active = false
                }
            }
            true
        }

        try {
            windowManager.addView(tab, params)
            handle = tab
        } catch (t: Throwable) {
            Log.e(TAG, "couldn't show edge handle", t)
            toast(R.string.screen_clip_handle_failed)
        }
    }


    private fun removeHandle() {
        handle?.let { runCatching { windowManager.removeView(it) } }
        handle = null
        handleParams = null
    }

    private fun setHandleVisible(visible: Boolean) {
        handle?.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun openPanel() {
        if (panel != null) {
            closePanel()
            return
        }
        val view = HistoryPanel(
            this,
            onCapture = {
                closePanel()
                capture()
            },
            onClose = { closePanel() }
        )
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.END or Gravity.TOP
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
        }
        try {
            windowManager.addView(view, params)
            panel = view
            setHandleVisible(false)
        } catch (t: Throwable) {
            Log.e(TAG, "couldn't open clipboard panel", t)
            toast(R.string.screen_clip_panel_failed)
        }
    }

    private fun closePanel() {
        panel?.let { runCatching { windowManager.removeViewImmediate(it) } }
        panel = null
        setHandleVisible(true)
    }

    private fun capture() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            toast(R.string.screen_clip_needs_android_11)
            return
        }
        if (busy || captureView != null || textView != null) return
        busy = true
        setHandleVisible(false)
        handler.postDelayed({ takeShot(0) }, 150)
    }

    private fun takeShot(attempt: Int) {
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                val buffer = result.hardwareBuffer
                val bitmap = try {
                    Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                } finally {
                    buffer.close()
                }
                if (bitmap == null) fail(R.string.screen_clip_read_failed) else showCapture(bitmap)
            }

            override fun onFailure(errorCode: Int) {
                if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && attempt < 2) {
                    handler.postDelayed({ takeShot(attempt + 1) }, 500)
                } else {
                    Log.e(TAG, "takeScreenshot failed with code $errorCode")
                    fail(screenshotError(errorCode))
                }
            }
        })
    }

    private fun screenshotError(code: Int): Int = when (code) {
        ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> R.string.screen_clip_secure_window
        ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> R.string.screen_clip_slow_down
        ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> R.string.screen_clip_access_lost
        ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> R.string.screen_clip_invalid_display
        else -> R.string.screen_clip_screenshot_failed
    }

    private fun showCapture(bitmap: Bitmap) {
        if (captureView != null) {
            bitmap.recycle()
            return
        }
        val overlay = CaptureOverlay(
            this,
            bitmap,
            onCopy = { rect ->
                runCatching { copyRegion(bitmap, rect) }.onFailure { t ->
                    Log.e(TAG, "copying screen region failed", t)
                    fail(R.string.screen_clip_copy_failed)
                }
            },
            onText = { rect ->
                runCatching { extractText(bitmap, rect) }.onFailure { t ->
                    Log.e(TAG, "extracting text from screen region failed", t)
                    fail(R.string.screen_clip_text_failed)
                }
            },
            onClose = { closeCapture() }
        )
        try {
            windowManager.addView(overlay, overlayParams())
            captureView = overlay
        } catch (t: Throwable) {
            Log.e(TAG, "couldn't show capture selection", t)
            bitmap.recycle()
            fail(R.string.screen_clip_selection_failed)
        }
    }

    private fun copyRegion(bitmap: Bitmap, rect: Rect) {
        val crop = crop(bitmap, rect)
        if (crop == null) {
            toast(R.string.screen_clip_selection_too_small)
            return
        }
        val width = crop.width
        val height = crop.height
        val dao = ClipboardDao.getInstance(this)
        if (dao == null) {
            Log.w(TAG, "clipboard dao unavailable, couldn't save screen clip")
            crop.recycle()
            closeCapture()
            toast(R.string.screen_clip_save_failed)
            return
        }
        val temp = File(ClipboardDao.clipFilesDir, "capture-${System.currentTimeMillis()}.png")
        val saved = try {
            temp.outputStream().use { crop.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } catch (t: Throwable) {
            Log.e(TAG, "couldn't save screen clip png", t)
            false
        }
        crop.recycle()
        closeCapture()
        if (!saved) {
            Log.w(TAG, "saving screen clip png failed")
            toast(R.string.screen_clip_save_failed)
            return
        }
        addCaptureFileToHistory(dao, temp)
        val ok = setImageClip(temp)
        temp.delete()
        if (!ok) Log.w(TAG, "setting screen clip as primary clip failed")
        toast(if (ok) getString(R.string.screen_clip_copied, width, height) else getString(R.string.screen_clip_copy_failed))
    }

    private fun addCaptureFileToHistory(dao: ClipboardDao, file: File) {
        val authority = getString(R.string.clipboard_provider_authority)
        val uri = runCatching { FileProvider.getUriForFile(this, authority, file) }
            .onFailure { Log.e(TAG, "couldn't get clip uri for capture file", it) }
            .getOrNull() ?: return
        val description = ClipDescription("Screen clip", arrayOf("image/png"))
        dao.addClipUri(System.currentTimeMillis(), false, uri, description, this)
    }

    private fun setImageClip(file: File): Boolean {
        val checksum = ChecksumCalculator.checksum(file) ?: return false
        val stored = File(ClipboardDao.clipFilesDir, "$checksum.png")
        if (!stored.exists()) return false
        val authority = getString(R.string.clipboard_provider_authority)
        val uri = runCatching { FileProvider.getUriForFile(this, authority, stored) }
            .onFailure { Log.e(TAG, "couldn't get clip uri for stored capture", it) }
            .getOrNull() ?: return false
        return runCatching {
            clipboardManager.setPrimaryClip(ClipData.newUri(contentResolver, "Screen clip", uri))
        }.onFailure { Log.e(TAG, "setting image clip failed", it) }.isSuccess
    }

    private fun extractText(bitmap: Bitmap, rect: Rect) {
        val crop = crop(bitmap, rect)
        if (crop == null) {
            toast(R.string.screen_clip_selection_too_small)
            return
        }
        captureView?.setBusy(true)
        Thread {
            val text = try {
                Ocr.recognize(this, crop)
            } catch (t: Throwable) {
                Log.e(TAG, "recognizing text in screen clip failed", t)
                ""
            }
            crop.recycle()
            handler.post {
                detachCapture()
                if (text.isBlank()) {
                    bitmap.recycle()
                    setHandleVisible(true)
                    busy = false
                    toast(R.string.screen_clip_no_text)
                } else {
                    showText(bitmap, text)
                }
            }
        }.start()
    }

    private fun crop(bitmap: Bitmap, rect: Rect): Bitmap? {
        val area = Rect(rect)
        if (!area.intersect(0, 0, bitmap.width, bitmap.height)) return null
        if (area.width() < 8 || area.height() < 8) return null
        return try {
            Bitmap.createBitmap(bitmap, area.left, area.top, area.width(), area.height())
        } catch (t: Throwable) {
            Log.e(TAG, "cropping screen clip failed", t)
            null
        }
    }

    private fun showText(bitmap: Bitmap, text: String) {
        val overlay = TextOverlay(
            this,
            bitmap,
            text,
            onCopy = { value ->
                runCatching { copyText(value) }.onFailure { t ->
                    Log.e(TAG, "copying recognized text failed", t)
                    fail(R.string.screen_clip_copy_failed)
                }
            },
            onClose = { closeText() }
        )
        try {
            windowManager.addView(overlay, overlayParams())
            textView = overlay
            textBitmap = bitmap
        } catch (t: Throwable) {
            Log.e(TAG, "couldn't show recognized text", t)
            fail(R.string.screen_clip_text_show_failed)
        }
    }

    private fun copyText(value: String) {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            toast(R.string.screen_clip_nothing_to_copy)
            return
        }
        ClipboardDao.getInstance(this)?.addClip(System.currentTimeMillis(), false, trimmed)
        val ok = runCatching {
            clipboardManager.setPrimaryClip(ClipData.newPlainText("Screen clip", trimmed))
        }.onFailure { Log.e(TAG, "setting text clip failed", it) }.isSuccess
        closeText()
        toast(if (ok) R.string.screen_clip_text_copied else R.string.screen_clip_copy_failed)
    }

    private fun closeCapture() {
        captureView?.let {
            runCatching { windowManager.removeViewImmediate(it) }
            it.bitmap.recycle()
        }
        captureView = null
        setHandleVisible(true)
        busy = false
    }

    private fun detachCapture() {
        captureView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        captureView = null
    }

    private fun closeText() {
        textView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        textView = null
        textBitmap?.recycle()
        textBitmap = null
        setHandleVisible(true)
        busy = false
    }

    private fun removeOverlays() {
        captureView?.let {
            runCatching { windowManager.removeViewImmediate(it) }
            it.bitmap.recycle()
        }
        captureView = null
        textView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        textView = null
        textBitmap?.recycle()
        textBitmap = null
        panel?.let { runCatching { windowManager.removeViewImmediate(it) } }
        panel = null
        busy = false
    }

    private fun fail(message: Int) {
        Log.w(TAG, getString(message))
        removeOverlays()
        setHandleVisible(true)
        toast(message)
    }

    private fun overlayParams(): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }

    private fun toast(message: Int) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Float): Int = (value * density).toInt()

    /** A hairline at the right edge of the touchable window. */
    @SuppressLint("ViewConstructor")
    private class HandleView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        var active = false
            set(value) {
                field = value
                invalidate()
            }

        var edgeRotation = Surface.ROTATION_0

        fun refreshColors() {
            invalidate()
        }

        private val rect = RectF()
        private val radii = FloatArray(8)
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            val horizontal = edgeRotation == Surface.ROTATION_90 || edgeRotation == Surface.ROTATION_270
            val bar = CapturePrefs.handleWidthPx(context).toFloat()
                .coerceAtMost(if (horizontal) height.toFloat() else width.toFloat())
            val right: Float
            val left: Float
            val bottom: Float
            val top: Float
            when (edgeRotation) {
                Surface.ROTATION_90 -> {
                    left = 0f
                    right = width.toFloat()
                    top = 0f
                    bottom = bar
                }
                Surface.ROTATION_270 -> {
                    left = 0f
                    right = width.toFloat()
                    top = (height - bar).coerceAtLeast(0f)
                    bottom = height.toFloat()
                }
                Surface.ROTATION_180 -> {
                    left = 0f
                    right = bar
                    top = 0f
                    bottom = height.toFloat()
                }
                else -> {
                    left = (width - bar).coerceAtLeast(0f)
                    right = width.toFloat()
                    top = 0f
                    bottom = height.toFloat()
                }
            }
            val radius = (if (horizontal) bottom - top else right - left) / 2f
            radii.fill(0f)
            when (edgeRotation) {
                Surface.ROTATION_90 -> {
                    radii[4] = radius
                    radii[5] = radius
                    radii[6] = radius
                    radii[7] = radius
                }
                Surface.ROTATION_270 -> {
                    radii[0] = radius
                    radii[1] = radius
                    radii[2] = radius
                    radii[3] = radius
                }
                Surface.ROTATION_180 -> {
                    radii[2] = radius
                    radii[3] = radius
                    radii[4] = radius
                    radii[5] = radius
                }
                else -> {
                    radii[0] = radius
                    radii[1] = radius
                    radii[6] = radius
                    radii[7] = radius
                }
            }

            val idleColor = CapturePrefs.handleColor(context)
            val fill = when {
                active -> CapturePrefs.dragColor(context)
                idleColor == CapturePrefs.NO_HANDLE_COLOR -> 0xEEFFFFFF.toInt()
                else -> idleColor
            }

            rect.set(left, top, right, bottom)
            path.reset()
            path.addRoundRect(rect, radii, Path.Direction.CW)
            paint.style = Paint.Style.FILL
            paint.color = fill
            canvas.drawPath(path, paint)

            if (bar >= 3f) {
                val inset = 0.5f
                rect.set(left + inset, top + inset, right - inset, bottom - inset)
                path.reset()
                path.addRoundRect(rect, radii, Path.Direction.CW)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1f
                paint.color = shadeOf(fill)
                canvas.drawPath(path, paint)
            }
        }

        /** A border that is the fill itself, a step darker or lighter. */
        private fun shadeOf(color: Int): Int {
            val r = Color.red(color)
            val g = Color.green(color)
            val b = Color.blue(color)
            val luma = (0.299 * r + 0.587 * g + 0.114 * b) / 255.0
            return if (luma > 0.5) {
                Color.argb(0xFF, (r * 0.65).toInt(), (g * 0.65).toInt(), (b * 0.65).toInt())
            } else {
                Color.argb(
                    0xFF,
                    r + ((255 - r) * 0.4).toInt(),
                    g + ((255 - g) * 0.4).toInt(),
                    b + ((255 - b) * 0.4).toInt()
                )
            }
        }
    }

    companion object {
        const val TAG = "CaptureService"

        fun serviceState(context: Context): CaptureServiceState {
            val enabled = Secure.getString(
                context.contentResolver,
                Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            val expected = ComponentName(context, CaptureService::class.java)
            val toggledOn = enabled.split(':').any { ComponentName.unflattenFromString(it) == expected }
            if (!toggledOn) return CaptureServiceState.DISABLED
            val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            val bound = runCatching {
                manager?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            }.getOrNull().orEmpty().any { info ->
                val service = info.resolveInfo.serviceInfo
                service.packageName == expected.packageName && service.name == expected.className
            }
            return if (bound) {
                CaptureServiceState.BOUND
            } else {
                Log.w(TAG, "screen clip service enabled in settings but not bound")
                CaptureServiceState.ENABLED_NOT_BOUND
            }
        }
    }
}
