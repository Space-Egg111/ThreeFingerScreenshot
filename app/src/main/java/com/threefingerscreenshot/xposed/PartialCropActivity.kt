package com.threefingerscreenshot.xposed

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Transparent full-screen region cropper launched by [ThreeFingerXposedModule] when a
 * three-finger touch-and-hold gesture completes.
 *
 * Keeps all UI and bitmap processing inside the app process (out of `system_server`):
 * 1. While the window stays invisible/transparent, captures the screen into a private cache file
 *    via root `su -c "screencap -p"` (with [MediaProjection] fallback if root is unavailable).
 * 2. Displays the frozen capture behind a `#99000000` dimmed scrim with a rounded
 *    `PorterDuff.Mode.CLEAR` cutout, corner L-brackets, edge drag handles, live `W × H` pill,
 *    and **Cancel** / **Full Screen** / **Save** controls.
 * 3. Crops and writes the PNG to `Pictures/Screenshots` via [MediaStore.Images.Media], copies
 *    the image URI to [ClipboardManager], cleans up cache & bitmaps, and finishes.
 */
class PartialCropActivity : ComponentActivity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerExecutor = Executors.newSingleThreadExecutor()

    private lateinit var rootContainer: FrameLayout
    private var cropView: CropOverlayView? = null
    private var frozenBitmap: Bitmap? = null
    private var cacheCaptureFile: File? = null
    private var isSaving = false
    private var pendingSaveCropToSelection = false
    private var pendingSaveCropRect: Rect? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode != RESULT_OK || result.data == null) {
            stopService(Intent(this, ScreenCaptureProjectionService::class.java))
            Toast.makeText(this, "Screen capture permission denied", Toast.LENGTH_SHORT).show()
            cleanupAndFinish()
            return@registerForActivityResult
        }

        // Wait briefly so the system MediaProjection consent dialog finishes fading away.
        mainHandler.postDelayed({
            captureViaMediaProjection(result.resultCode, result.data!!)
        }, 280L)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        disableActivityTransitions()
        super.onCreate(savedInstanceState)

        configureFullscreenWindow()

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (!isSaving) cleanupAndFinish()
                }
            },
        )

        rootContainer = FrameLayout(this).apply {
            visibility = View.INVISIBLE
            setBackgroundColor(Color.TRANSPARENT)
        }
        setContentView(rootContainer)

        val captureFile = File(cacheDir, CACHE_FILE_NAME)
        cacheCaptureFile = captureFile

        workerExecutor.execute {
            val bitmap = captureViaRootScreencap(captureFile)
            mainHandler.post {
                if (isFinishing || isDestroyed) {
                    bitmap?.recycle()
                    return@post
                }
                if (bitmap == null) {
                    Log.w(TAG, "Initial root screencap returned null; opening transparent crop scrim")
                }
                showCropUi(bitmap)
            }
        }
    }

    private fun configureFullscreenWindow() {
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
        )
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    @Suppress("DEPRECATION")
    private fun disableActivityTransitions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            overridePendingTransition(0, 0)
        }
    }

    private fun captureViaRootScreencap(targetFile: File): Bitmap? {
        return try {
            if (targetFile.exists()) targetFile.delete()
            val process = ProcessBuilder("su", "-c", "screencap -p")
                .redirectErrorStream(false)
                .start()

            FileOutputStream(targetFile).use { out ->
                process.inputStream.copyTo(out)
            }
            val finished = process.waitFor(5, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                Log.w(TAG, "Root screencap timed out")
                return null
            }

            val exitCode = process.exitValue()
            if (exitCode != 0 || !targetFile.exists() || targetFile.length() <= 0L) {
                val err = runCatching {
                    process.errorStream.bufferedReader().use { it.readText() }
                }.getOrNull()
                Log.w(TAG, "Root screencap failed (exit=$exitCode): $err")
                return null
            }

            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(targetFile.absolutePath, opts)
        } catch (t: Throwable) {
            Log.w(TAG, "Root screencap exception; falling back to MediaProjection", t)
            null
        } finally {
            runCatching {
                if (targetFile.exists()) targetFile.delete()
            }
        }
    }

    private fun startMediaProjectionFallback() {
        try {
            startForegroundService(Intent(this, ScreenCaptureProjectionService::class.java))
            val mpm = getSystemService(MediaProjectionManager::class.java)
                ?: error("MediaProjectionManager unavailable")
            projectionLauncher.launch(mpm.createScreenCaptureIntent())
        } catch (t: Throwable) {
            Log.e(TAG, "MediaProjection fallback failed to launch", t)
            stopService(Intent(this, ScreenCaptureProjectionService::class.java))
            Toast.makeText(this, "Unable to capture screen", Toast.LENGTH_SHORT).show()
            cleanupAndFinish()
        }
    }

    private fun captureViaMediaProjection(resultCode: Int, data: Intent) {
        try {
            val mpm = getSystemService(MediaProjectionManager::class.java)
                ?: error("MediaProjectionManager unavailable")
            val projection = mpm.getMediaProjection(resultCode, data)
                ?: error("MediaProjectionManager.getMediaProjection returned null")
            mediaProjection = projection

            val metrics = windowManager.currentWindowMetrics
            val bounds = metrics.bounds
            val width = bounds.width().coerceAtLeast(1)
            val height = bounds.height().coerceAtLeast(1)
            val densityDpi = resources.displayMetrics.densityDpi

            val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            imageReader = reader

            var captured = false
            projection.registerCallback(
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        releaseProjectionResources()
                    }
                },
                mainHandler,
            )

            reader.setOnImageAvailableListener({ r ->
                if (captured) return@setOnImageAvailableListener
                val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                captured = true
                try {
                    val plane = image.planes[0]
                    val buffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * width
                    val paddedBitmap = Bitmap.createBitmap(
                        width + rowPadding / pixelStride,
                        height,
                        Bitmap.Config.ARGB_8888,
                    )
                    paddedBitmap.copyPixelsFromBuffer(buffer)
                    val cropped = if (paddedBitmap.width != width || paddedBitmap.height != height) {
                        Bitmap.createBitmap(paddedBitmap, 0, 0, width, height).also {
                            paddedBitmap.recycle()
                        }
                    } else {
                        paddedBitmap
                    }

                    // Cache to private file as backup & release projection immediately
                    cacheCaptureFile?.let { file ->
                        runCatching {
                            FileOutputStream(file).use { out ->
                                cropped.compress(Bitmap.CompressFormat.PNG, 100, out)
                            }
                            file.delete()
                        }
                    }

                    releaseProjectionResources()
                    if (!isFinishing && !isDestroyed) {
                        if (isSaving) {
                            frozenBitmap = cropped
                            saveBitmapAndFinish(
                                sourceBitmap = cropped,
                                cropRect = if (pendingSaveCropToSelection) pendingSaveCropRect else null,
                            )
                        } else {
                            showCropUi(cropped)
                        }
                    } else {
                        cropped.recycle()
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "Failed extracting MediaProjection frame", t)
                    releaseProjectionResources()
                    cleanupAndFinish()
                } finally {
                    image.close()
                }
            }, mainHandler)

            virtualDisplay = projection.createVirtualDisplay(
                "ThreeFingerPartialCapture",
                width,
                height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                mainHandler,
            )
        } catch (t: Throwable) {
            Log.e(TAG, "MediaProjection capture failed", t)
            releaseProjectionResources()
            Toast.makeText(this, "Screen capture failed", Toast.LENGTH_SHORT).show()
            cleanupAndFinish()
        }
    }

    private fun releaseProjectionResources() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        runCatching { stopService(Intent(this, ScreenCaptureProjectionService::class.java)) }
    }

    private fun showCropUi(bitmap: Bitmap?) {
        frozenBitmap = bitmap
        rootContainer.removeAllViews()

        val overlay = CropOverlayView(bitmap)
        cropView = overlay
        rootContainer.addView(
            overlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        val pillBar = buildBottomPillBar()
        val pillLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
        ).apply {
            bottomMargin = dp(32f).roundToInt()
        }
        rootContainer.addView(pillBar, pillLp)

        rootContainer.setOnApplyWindowInsetsListener { _, insets ->
            val sysBars = insets.getInsets(WindowInsets.Type.systemBars())
            val lp = pillBar.layoutParams as FrameLayout.LayoutParams
            val targetMargin = max(sysBars.bottom, dp(16f).roundToInt()) + dp(20f).roundToInt()
            if (lp.bottomMargin != targetMargin) {
                lp.bottomMargin = targetMargin
                pillBar.layoutParams = lp
            }
            insets
        }

        rootContainer.alpha = 0f
        rootContainer.visibility = View.VISIBLE
        rootContainer.animate().alpha(1f).setDuration(120L).start()
    }

    private fun buildBottomPillBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val padH = dp(10f).roundToInt()
            val padV = dp(8f).roundToInt()
            setPadding(padH, padV, padH, padV)
            elevation = dp(12f)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(999f)
                setColor(Color.argb(235, 25, 28, 34))
                setStroke(dp(1f).roundToInt().coerceAtLeast(1), Color.argb(45, 255, 255, 255))
            }
        }

        val cancelBtn = createPillActionButton(
            label = "Cancel",
            iconKind = ActionIconKind.CANCEL,
            primary = false,
        ) {
            if (!isSaving) {
                playHaptic(VibrationEffect.EFFECT_TICK)
                cleanupAndFinish()
            }
        }

        val fullBtn = createPillActionButton(
            label = "Full Screen",
            iconKind = ActionIconKind.FULLSCREEN,
            primary = false,
        ) {
            if (!isSaving) {
                saveAndFinish(cropToSelection = false)
            }
        }

        val saveBtn = createPillActionButton(
            label = "Save",
            iconKind = ActionIconKind.SAVE,
            primary = true,
        ) {
            if (!isSaving) {
                saveAndFinish(cropToSelection = true)
            }
        }

        bar.addView(cancelBtn)
        bar.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(6f).roundToInt(), 1) })
        bar.addView(fullBtn)
        bar.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(6f).roundToInt(), 1) })
        bar.addView(saveBtn)
        return bar
    }

    private enum class ActionIconKind {
        CANCEL,
        FULLSCREEN,
        SAVE,
    }

    private fun createPillActionButton(
        label: String,
        iconKind: ActionIconKind,
        primary: Boolean,
        onClick: () -> Unit,
    ): View {
        val fgColor = if (primary) Color.rgb(6, 46, 111) else Color.rgb(227, 226, 230)
        val bgColor = if (primary) Color.rgb(168, 199, 250) else Color.argb(32, 255, 255, 255)

        val btn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            val padH = dp(14f).roundToInt()
            val padV = dp(10f).roundToInt()
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(999f)
                setColor(bgColor)
            }
            setOnClickListener { onClick() }
        }

        val iconView = ImageView(this).apply {
            val size = dp(18f).roundToInt()
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                marginEnd = dp(6f).roundToInt()
            }
            setImageDrawable(ActionVectorDrawable(iconKind, fgColor, dp(1.8f)))
        }

        val textView = TextView(this).apply {
            text = label
            setTextColor(fgColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = if (primary) Typeface.DEFAULT_BOLD else Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isSingleLine = true
        }

        btn.addView(iconView)
        btn.addView(textView)
        return btn
    }

    private fun saveAndFinish(cropToSelection: Boolean) {
        val cropRect = if (cropToSelection) {
            cropView?.computeBitmapCropRect()
        } else {
            null
        }

        isSaving = true
        pendingSaveCropToSelection = cropToSelection
        pendingSaveCropRect = cropRect
        playHaptic(VibrationEffect.EFFECT_CLICK)
        rootContainer.visibility = View.INVISIBLE

        val existingBitmap = frozenBitmap
        if (existingBitmap != null) {
            saveBitmapAndFinish(existingBitmap, cropRect)
            return
        }

        // Initial root screencap failed; retry briefly after hiding scrim, else MediaProjection fallback.
        val captureFile = cacheCaptureFile ?: File(cacheDir, CACHE_FILE_NAME).also {
            cacheCaptureFile = it
        }
        workerExecutor.execute {
            val captured = captureViaRootScreencap(captureFile)
            mainHandler.post {
                if (isFinishing || isDestroyed) {
                    captured?.recycle()
                    return@post
                }
                if (captured != null) {
                    frozenBitmap = captured
                    saveBitmapAndFinish(captured, cropRect)
                } else {
                    startMediaProjectionFallback()
                }
            }
        }
    }

    private fun saveBitmapAndFinish(sourceBitmap: Bitmap, cropRect: Rect?) {
        workerExecutor.execute {
            var outputBitmap: Bitmap? = null
            try {
                outputBitmap = if (cropRect != null) {
                    val left = cropRect.left.coerceIn(0, sourceBitmap.width - 1)
                    val top = cropRect.top.coerceIn(0, sourceBitmap.height - 1)
                    val right = cropRect.right.coerceIn(left + 1, sourceBitmap.width)
                    val bottom = cropRect.bottom.coerceIn(top + 1, sourceBitmap.height)
                    Bitmap.createBitmap(
                        sourceBitmap,
                        left,
                        top,
                        right - left,
                        bottom - top,
                    )
                } else {
                    sourceBitmap
                }

                val savedUri = writeBitmapToMediaStore(outputBitmap)
                mainHandler.post {
                    if (savedUri != null) {
                        copyUriToClipboard(savedUri)
                        Toast.makeText(applicationContext, "Screenshot saved", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(applicationContext, "Failed to save screenshot", Toast.LENGTH_SHORT).show()
                    }
                    cleanupAndFinish()
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Failed saving cropped screenshot", t)
                mainHandler.post {
                    Toast.makeText(applicationContext, "Failed to save screenshot", Toast.LENGTH_SHORT).show()
                    cleanupAndFinish()
                }
            } finally {
                if (outputBitmap != null && outputBitmap !== sourceBitmap && !outputBitmap.isRecycled) {
                    outputBitmap.recycle()
                }
            }
        }
    }

    private fun writeBitmapToMediaStore(bitmap: Bitmap): Uri? {
        val resolver = contentResolver
        val nowMs = System.currentTimeMillis()
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(nowMs))
        val displayName = "Screenshot_$timestamp.png"

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(
                MediaStore.Images.Media.RELATIVE_PATH,
                "${Environment.DIRECTORY_PICTURES}/Screenshots",
            )
            put(MediaStore.Images.Media.DATE_TAKEN, nowMs)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return null

        return try {
            val stream = resolver.openOutputStream(uri)
                ?: error("ContentResolver.openOutputStream returned null")
            stream.use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    error("Bitmap.compress(PNG) returned false")
                }
            }
            val publishValues = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            resolver.update(uri, publishValues, null, null)
            uri
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    private fun copyUriToClipboard(uri: Uri) {
        runCatching {
            val clipboard = getSystemService(ClipboardManager::class.java) ?: return
            val clip = ClipData.newUri(contentResolver, "Screenshot", uri)
            clipboard.setPrimaryClip(clip)
        }.onFailure { tr ->
            Log.w(TAG, "Failed to copy screenshot URI to clipboard", tr)
        }
    }

    private fun playHaptic(effectId: Int) {
        runCatching {
            val vibrator = getSystemService(VibratorManager::class.java)?.defaultVibrator
                ?: getSystemService(Vibrator::class.java)
            vibrator?.vibrate(VibrationEffect.createPredefined(effectId))
        }
    }

    private fun cleanupAndFinish() {
        releaseProjectionResources()
        cropView?.clearBitmapReference()
        cropView = null
        val bmp = frozenBitmap
        frozenBitmap = null
        if (bmp != null && !bmp.isRecycled) {
            bmp.recycle()
        }
        cacheCaptureFile?.let { file ->
            runCatching { if (file.exists()) file.delete() }
        }
        finish()
        disableActivityTransitions()
    }

    override fun onDestroy() {
        releaseProjectionResources()
        cropView?.clearBitmapReference()
        cropView = null
        val bmp = frozenBitmap
        frozenBitmap = null
        if (bmp != null && !bmp.isRecycled) {
            bmp.recycle()
        }
        cacheCaptureFile?.let { file ->
            runCatching { if (file.exists()) file.delete() }
        }
        workerExecutor.shutdown()
        super.onDestroy()
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private enum class DragMode {
        NONE,
        MOVE,
        TOP_LEFT,
        TOP_RIGHT,
        BOTTOM_LEFT,
        BOTTOM_RIGHT,
        LEFT,
        TOP,
        RIGHT,
        BOTTOM,
    }

    private inner class CropOverlayView(
        private var bitmap: Bitmap?,
    ) : View(this@PartialCropActivity) {

        private val density = resources.displayMetrics.density

        private val cornerRadiusPx = 14f * density
        private val bracketLengthPx = 22f * density
        private val bracketStrokePx = 3.5f * density
        private val edgeHandleLengthPx = 22f * density
        private val handleTouchRadiusPx = 28f * density
        private val minBoxSizePx = 48f * density

        private val selectionRect = RectF()
        private var initialized = false

        private var activeDragMode = DragMode.NONE
        private var lastTouchX = 0f
        private var lastTouchY = 0f

        private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#99000000")
            style = Paint.Style.FILL
        }
        private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(115, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = 1.2f * density
        }
        private val handleShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(110, 0, 0, 0)
            style = Paint.Style.STROKE
            strokeWidth = bracketStrokePx + 2.2f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = bracketStrokePx
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(215, 22, 24, 29)
            style = Paint.Style.FILL
        }
        private val pillStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(60, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
        }
        private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                12f,
                resources.displayMetrics,
            )
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            textAlign = Paint.Align.CENTER
        }
        private val bracketPath = Path()
        private val destBounds = RectF()
        private val pillRect = RectF()

        fun clearBitmapReference() {
            bitmap = null
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (!initialized && w > 0 && h > 0) {
                val fw = w.toFloat()
                val fh = h.toFloat()
                val boxW = (fw * 0.76f).coerceAtLeast(minBoxSizePx).coerceAtMost(fw)
                val boxH = (fh * 0.42f).coerceAtLeast(minBoxSizePx).coerceAtMost(fh)
                val left = (fw - boxW) * 0.5f
                val top = (fh - boxH) * 0.46f
                selectionRect.set(left, top, left + boxW, top + boxH)
                initialized = true
            }
        }

        fun computeBitmapCropRect(): Rect {
            val bmp = bitmap
            val targetW = bmp?.width ?: max(width, 1)
            val targetH = bmp?.height ?: max(height, 1)
            val vw = max(width, 1).toFloat()
            val vh = max(height, 1).toFloat()
            val scaleX = targetW / vw
            val scaleY = targetH / vh

            val left = (selectionRect.left * scaleX).roundToInt().coerceIn(0, targetW - 1)
            val top = (selectionRect.top * scaleY).roundToInt().coerceIn(0, targetH - 1)
            val right = (selectionRect.right * scaleX).roundToInt().coerceIn(left + 1, targetW)
            val bottom = (selectionRect.bottom * scaleY).roundToInt().coerceIn(top + 1, targetH)
            return Rect(left, top, right, bottom)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val x = event.x
            val y = event.y
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activeDragMode = hitTestDragMode(x, y)
                    lastTouchX = x
                    lastTouchY = y
                    return activeDragMode != DragMode.NONE
                }

                MotionEvent.ACTION_MOVE -> {
                    if (activeDragMode == DragMode.NONE) return false
                    val dx = x - lastTouchX
                    val dy = y - lastTouchY
                    lastTouchX = x
                    lastTouchY = y
                    applyDragDelta(dx, dy)
                    invalidate()
                    return true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    activeDragMode = DragMode.NONE
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        private fun hitTestDragMode(x: Float, y: Float): DragMode {
            val r = selectionRect
            val tol = handleTouchRadiusPx

            if (hypot(x - r.left, y - r.top) <= tol) return DragMode.TOP_LEFT
            if (hypot(x - r.right, y - r.top) <= tol) return DragMode.TOP_RIGHT
            if (hypot(x - r.left, y - r.bottom) <= tol) return DragMode.BOTTOM_LEFT
            if (hypot(x - r.right, y - r.bottom) <= tol) return DragMode.BOTTOM_RIGHT

            if (abs(x - r.left) <= tol && y in (r.top - tol)..(r.bottom + tol)) return DragMode.LEFT
            if (abs(x - r.right) <= tol && y in (r.top - tol)..(r.bottom + tol)) return DragMode.RIGHT
            if (abs(y - r.top) <= tol && x in (r.left - tol)..(r.right + tol)) return DragMode.TOP
            if (abs(y - r.bottom) <= tol && x in (r.left - tol)..(r.right + tol)) return DragMode.BOTTOM

            if (r.contains(x, y)) return DragMode.MOVE
            return DragMode.NONE
        }

        private fun applyDragDelta(dx: Float, dy: Float) {
            val maxW = width.toFloat()
            val maxH = height.toFloat()
            val r = selectionRect

            when (activeDragMode) {
                DragMode.MOVE -> {
                    val clampedDx = dx.coerceIn(-r.left, maxW - r.right)
                    val clampedDy = dy.coerceIn(-r.top, maxH - r.bottom)
                    r.offset(clampedDx, clampedDy)
                }

                DragMode.TOP_LEFT -> {
                    r.left = (r.left + dx).coerceIn(0f, r.right - minBoxSizePx)
                    r.top = (r.top + dy).coerceIn(0f, r.bottom - minBoxSizePx)
                }

                DragMode.TOP_RIGHT -> {
                    r.right = (r.right + dx).coerceIn(r.left + minBoxSizePx, maxW)
                    r.top = (r.top + dy).coerceIn(0f, r.bottom - minBoxSizePx)
                }

                DragMode.BOTTOM_LEFT -> {
                    r.left = (r.left + dx).coerceIn(0f, r.right - minBoxSizePx)
                    r.bottom = (r.bottom + dy).coerceIn(r.top + minBoxSizePx, maxH)
                }

                DragMode.BOTTOM_RIGHT -> {
                    r.right = (r.right + dx).coerceIn(r.left + minBoxSizePx, maxW)
                    r.bottom = (r.bottom + dy).coerceIn(r.top + minBoxSizePx, maxH)
                }

                DragMode.LEFT -> r.left = (r.left + dx).coerceIn(0f, r.right - minBoxSizePx)
                DragMode.RIGHT -> r.right = (r.right + dx).coerceIn(r.left + minBoxSizePx, maxW)
                DragMode.TOP -> r.top = (r.top + dy).coerceIn(0f, r.bottom - minBoxSizePx)
                DragMode.BOTTOM -> r.bottom = (r.bottom + dy).coerceIn(r.top + minBoxSizePx, maxH)
                DragMode.NONE -> Unit
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val bmp = bitmap
            if (bmp != null && !bmp.isRecycled) {
                destBounds.set(0f, 0f, w, h)
                canvas.drawBitmap(bmp, null, destBounds, bitmapPaint)
            }

            val saveCount = canvas.saveLayer(0f, 0f, w, h, null)
            canvas.drawRect(0f, 0f, w, h, scrimPaint)
            canvas.drawRoundRect(selectionRect, cornerRadiusPx, cornerRadiusPx, clearPaint)
            canvas.restoreToCount(saveCount)

            canvas.drawRoundRect(selectionRect, cornerRadiusPx, cornerRadiusPx, borderPaint)
            drawCornerBracketsAndEdgeHandles(canvas)
            drawResolutionPill(canvas, w)
        }

        private fun drawCornerBracketsAndEdgeHandles(canvas: Canvas) {
            val l = selectionRect.left
            val t = selectionRect.top
            val r = selectionRect.right
            val b = selectionRect.bottom
            val arm = min(bracketLengthPx, min(selectionRect.width(), selectionRect.height()) * 0.35f)
            val edgeArm = min(edgeHandleLengthPx, min(selectionRect.width(), selectionRect.height()) * 0.25f) * 0.5f

            bracketPath.reset()
            bracketPath.moveTo(l, t + arm)
            bracketPath.lineTo(l, t)
            bracketPath.lineTo(l + arm, t)

            bracketPath.moveTo(r - arm, t)
            bracketPath.lineTo(r, t)
            bracketPath.lineTo(r, t + arm)

            bracketPath.moveTo(l, b - arm)
            bracketPath.lineTo(l, b)
            bracketPath.lineTo(l + arm, b)

            bracketPath.moveTo(r - arm, b)
            bracketPath.lineTo(r, b)
            bracketPath.lineTo(r, b - arm)

            val cx = selectionRect.centerX()
            val cy = selectionRect.centerY()
            if (edgeArm > 2f * density) {
                bracketPath.moveTo(cx - edgeArm, t)
                bracketPath.lineTo(cx + edgeArm, t)
                bracketPath.moveTo(cx - edgeArm, b)
                bracketPath.lineTo(cx + edgeArm, b)
                bracketPath.moveTo(l, cy - edgeArm)
                bracketPath.lineTo(l, cy + edgeArm)
                bracketPath.moveTo(r, cy - edgeArm)
                bracketPath.lineTo(r, cy + edgeArm)
            }

            canvas.drawPath(bracketPath, handleShadowPaint)
            canvas.drawPath(bracketPath, handlePaint)
        }

        private fun drawResolutionPill(canvas: Canvas, viewWidth: Float) {
            val crop = computeBitmapCropRect()
            val label = "${crop.width()} × ${crop.height()}"
            val textWidth = pillTextPaint.measureText(label)
            val padH = 12f * density
            val padV = 6f * density
            val fm = pillTextPaint.fontMetrics
            val textHeight = fm.descent - fm.ascent
            val pillW = textWidth + padH * 2f
            val pillH = textHeight + padV * 2f
            val gap = 10f * density

            val centerX = selectionRect.centerX().coerceIn(
                pillW * 0.5f + 12f * density,
                viewWidth - pillW * 0.5f - 12f * density,
            )
            val top = if (selectionRect.top >= pillH + gap + 8f * density) {
                selectionRect.top - pillH - gap
            } else {
                selectionRect.top + gap
            }

            pillRect.set(centerX - pillW * 0.5f, top, centerX + pillW * 0.5f, top + pillH)
            val pillRadius = pillH * 0.5f
            canvas.drawRoundRect(pillRect, pillRadius, pillRadius, pillBgPaint)
            canvas.drawRoundRect(pillRect, pillRadius, pillRadius, pillStrokePaint)

            val baseline = pillRect.centerY() - (fm.ascent + fm.descent) * 0.5f
            canvas.drawText(label, pillRect.centerX(), baseline, pillTextPaint)
        }
    }

    private class ActionVectorDrawable(
        private val kind: ActionIconKind,
        color: Int,
        strokeWidthPx: Float,
    ) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = strokeWidthPx
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            val l = b.left.toFloat()
            val t = b.top.toFloat()
            if (w <= 0f || h <= 0f) return

            path.reset()
            when (kind) {
                ActionIconKind.CANCEL -> {
                    val m = 0.24f
                    path.moveTo(l + w * m, t + h * m)
                    path.lineTo(l + w * (1f - m), t + h * (1f - m))
                    path.moveTo(l + w * (1f - m), t + h * m)
                    path.lineTo(l + w * m, t + h * (1f - m))
                }

                ActionIconKind.FULLSCREEN -> {
                    val m = 0.16f
                    val arm = 0.24f
                    path.moveTo(l + w * m, t + h * (m + arm))
                    path.lineTo(l + w * m, t + h * m)
                    path.lineTo(l + w * (m + arm), t + h * m)
                    path.moveTo(l + w * (1f - m - arm), t + h * m)
                    path.lineTo(l + w * (1f - m), t + h * m)
                    path.lineTo(l + w * (1f - m), t + h * (m + arm))
                    path.moveTo(l + w * m, t + h * (1f - m - arm))
                    path.lineTo(l + w * m, t + h * (1f - m))
                    path.lineTo(l + w * (m + arm), t + h * (1f - m))
                    path.moveTo(l + w * (1f - m - arm), t + h * (1f - m))
                    path.lineTo(l + w * (1f - m), t + h * (1f - m))
                    path.lineTo(l + w * (1f - m), t + h * (1f - m - arm))
                }

                ActionIconKind.SAVE -> {
                    path.moveTo(l + w * 0.20f, t + h * 0.54f)
                    path.lineTo(l + w * 0.42f, t + h * 0.75f)
                    path.lineTo(l + w * 0.82f, t + h * 0.28f)
                }
            }
            canvas.drawPath(path, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    companion object {
        private const val TAG = "PartialCropActivity"
        private const val CACHE_FILE_NAME = "partial_capture.png"
    }
}
