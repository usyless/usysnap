package uk.usyless.usysnap.snapkey

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.RoundedCorner
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pixel- and timing-matched replica of ColorOS 17's native Find X9 Pro screenshot capture
 * animation & interactive bottom-left floating preview, rendered via
 * [WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY] (zero extra permissions):
 *
 * 1. **Phase 1 (`0..117 ms`)**: Linear full-screen pure-black scrim (`0% -> 15%` opacity),
 *    then snaps off at `117 ms`.
 * 2. **Phase 2 (`117..417 ms`)**:
 *    - Full-screen captured screenshot card appears clipped to the hardware display corner radius
 *      with a `15%` pure-white wash overlay (lifting black levels without darkening whites),
 *      holds `10 ms`, then shrinks over `290 ms` (`PathInterpolator(0.10, 0.10, 0.10, 0.90)`)
 *      into the bottom-left corner while the white wash fades out (`220 ms`) and the matte
 *      `#404040` frame (`4.25 dp`) grows and fades in (`0% -> 100%`).
 *    - Stationary `#404040` action pills ("Store in Timeline", "Share") fade in smoothly on top
 *      of the shrinking card (`117..417 ms`, `PathInterpolator(0.33, 0.10, 0.30, 1.0)`).
 * 3. **Phase 3 (Interactive)**: Seamless 0 px handoff to a flush-left (`x = 0`) touchable window
 *    for 4.5 seconds before sliding off the physical left bezel, dismissing early on any outside
 *    touch (`FLAG_WATCH_OUTSIDE_TOUCH`) or a left swipe.
 */
class ScreenshotPreviewOverlay(private val context: Context) {

    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var transitionView: ScreenshotTransitionView? = null
    private var interactiveRoot: SwipeDismissPreviewContainer? = null
    private var interactiveContent: View? = null
    private var activeBitmap: Bitmap? = null
    private var activeOnDismissed: (() -> Unit)? = null
    private var autoDismissRunnable: Runnable? = null
    private var isDismissing = false
    private var showGeneration = 0L

    fun show(
        previewBitmap: Bitmap,
        fullScreenWidth: Int,
        fullScreenHeight: Int,
        onTapPreview: () -> Unit,
        onTapStoreInTimeline: (onResult: (Boolean) -> Unit) -> Unit,
        onTapShare: () -> Unit,
        onDismissed: () -> Unit = {},
    ) {
        mainHandler.post {
            cleanupNow()

            val wm = windowManager ?: run {
                previewBitmap.recycle()
                onDismissed()
                return@post
            }
            val metrics = wm.currentWindowMetrics
            val screenW = metrics.bounds.width().coerceAtLeast(1)
            val screenH = metrics.bounds.height().coerceAtLeast(1)
            val screenCornerRadiusPx = metrics.windowInsets
                .getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)
                ?.radius
                ?.toFloat()
                ?.takeIf { it > 0f }
                ?: dp(42f)

            val geom = computeGeometry(
                screenW = screenW,
                screenH = screenH,
                bitmapW = fullScreenWidth.coerceAtLeast(1),
                bitmapH = fullScreenHeight.coerceAtLeast(1),
            )

            activeBitmap = previewBitmap
            activeOnDismissed = onDismissed
            isDismissing = false
            val currentGen = ++showGeneration

            // Stage 1 + Stage 2: Full-screen non-touchable animation window
            val animView = ScreenshotTransitionView(
                context = context,
                bitmap = previewBitmap,
                screenW = screenW,
                screenH = screenH,
                screenCornerRadiusPx = screenCornerRadiusPx,
                geom = geom,
            )
            val animParams = WindowManager.LayoutParams(
                screenW,
                screenH,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.LEFT
                x = 0
                y = 0
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }

            try {
                wm.addView(animView, animParams)
                transitionView = animView
            } catch (_: Exception) {
                cleanupNow()
                return@post
            }

            animView.startAnimation(
                onSettled = {
                    if (showGeneration != currentGen || transitionView !== animView) return@startAnimation
                    attachInteractiveOverlay(
                        wm = wm,
                        animViewToReplace = animView,
                        previewBitmap = previewBitmap,
                        geom = geom,
                        generation = currentGen,
                        onTapPreview = onTapPreview,
                        onTapStoreInTimeline = onTapStoreInTimeline,
                        onTapShare = onTapShare,
                    )
                },
            )
        }
    }

    /**
     * Immediately removes any active transition or interactive preview window without animation.
     * Returns true if a window was visible and removed.
     */
    fun dismissImmediately(): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            val hadWindow = transitionView != null || interactiveRoot != null
            cleanupNow()
            return hadWindow
        }
        var hadWindow = false
        val latch = java.util.concurrent.CountDownLatch(1)
        mainHandler.post {
            hadWindow = transitionView != null || interactiveRoot != null
            cleanupNow()
            latch.countDown()
        }
        try {
            latch.await()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return hadWindow
    }

    private fun attachInteractiveOverlay(
        wm: WindowManager,
        animViewToReplace: ScreenshotTransitionView,
        previewBitmap: Bitmap,
        geom: PreviewGeometry,
        generation: Long,
        onTapPreview: () -> Unit,
        onTapStoreInTimeline: (onResult: (Boolean) -> Unit) -> Unit,
        onTapShare: () -> Unit,
    ) {
        val column = LinearLayout(context).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.LEFT
            clipChildren = false
            clipToPadding = false
            // Left padding equals leftMarginPx while window starts flush at x = 0 so sliding left
            // travels seamlessly all the way off the physical left bezel with zero clipping gap.
            setPadding(geom.leftMarginPx, geom.windowPadPx, geom.windowPadPx, geom.windowPadPx)
        }

        val container = SwipeDismissPreviewContainer(
            context = context,
            dragTarget = column,
            exitSlideDistancePx = (geom.leftMarginPx + max(geom.thumbWidthPx, geom.pillWidthPx) + geom.windowPadPx).toFloat(),
            isDismissingProvider = { isDismissing || showGeneration != generation },
            onTouchOutside = { slideOutAndRemove(geom) },
            onSwipeDismissStart = {
                isDismissing = true
                cancelAutoDismissTimer()
            },
            onSwipeDismissed = {
                if (showGeneration == generation) {
                    cleanupNow()
                }
            },
            onUserInteractionStart = { cancelAutoDismissTimer() },
            onUserInteractionReset = {
                if (!isDismissing && showGeneration == generation) {
                    scheduleAutoDismiss(AUTO_DISMISS_MS, geom)
                }
            },
        )
        container.layoutDirection = View.LAYOUT_DIRECTION_LTR

        // 1. Framed screenshot thumbnail matching ColorOS 17 flat matte #404040 bezel (no shadow/rim)
        val borderPx = geom.thumbBorderPx
        val outerRadius = geom.thumbOuterRadiusPx
        val innerRadius = geom.thumbInnerRadiusPx

        val thumbFrame = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = outerRadius
                setColor(COLOR_SURFACE)
            }
            setPadding(borderPx, borderPx, borderPx, borderPx)
            isClickable = true
            isFocusable = false
            setOnClickListener {
                if (isDismissing || showGeneration != generation) return@setOnClickListener
                slideOutAndRemove(geom)
                onTapPreview()
            }
        }

        val thumbImage = ImageView(context).apply {
            setImageBitmap(previewBitmap)
            // Inner dimensions match bitmap aspect ratio exactly, so FIT_XY has zero distortion or crop shift.
            scaleType = ImageView.ScaleType.FIT_XY
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, innerRadius)
                }
            }
        }
        thumbFrame.addView(
            thumbImage,
            FrameLayout.LayoutParams(geom.innerWidthPx, geom.innerHeightPx),
        )
        column.addView(
            thumbFrame,
            LinearLayout.LayoutParams(geom.thumbWidthPx, geom.thumbHeightPx),
        )

        // 2. "Store in Timeline" pill button (horizontal marquee like ColorOS "Snap to Mind Space")
        var stored = false
        var storing = false
        val storePill = createActionPill(
            text = "Store in Timeline",
            widthPx = geom.pillWidthPx,
            heightPx = geom.pillHeightPx,
            enableMarquee = true,
        )
        storePill.setOnClickListener {
            if (isDismissing || showGeneration != generation || stored || storing) return@setOnClickListener
            storing = true
            cancelAutoDismissTimer()
            storePill.text = "Storing…"
            onTapStoreInTimeline { ok ->
                if (showGeneration != generation || interactiveRoot !== container) return@onTapStoreInTimeline
                storing = false
                if (ok) {
                    stored = true
                    storePill.text = "Stored ✓"
                    storePill.background = createPillBackground(
                        fillColor = COLOR_PILL_STORED_FILL,
                        radiusPx = geom.pillHeightPx / 2f,
                    )
                    if (!isDismissing) {
                        scheduleAutoDismiss(POST_STORE_DISMISS_MS, geom)
                    }
                } else {
                    storePill.text = "Store in Timeline"
                    if (!isDismissing) {
                        scheduleAutoDismiss(AUTO_DISMISS_MS, geom)
                    }
                }
            }
        }
        column.addView(
            storePill,
            LinearLayout.LayoutParams(geom.pillWidthPx, geom.pillHeightPx).apply {
                topMargin = geom.cardToPillGapPx
            },
        )

        // 3. "Share" pill button
        val sharePill = createActionPill(
            text = "Share",
            widthPx = geom.pillWidthPx,
            heightPx = geom.pillHeightPx,
            enableMarquee = false,
        )
        sharePill.setOnClickListener {
            if (isDismissing || showGeneration != generation) return@setOnClickListener
            slideOutAndRemove(geom)
            onTapShare()
        }
        column.addView(
            sharePill,
            LinearLayout.LayoutParams(geom.pillWidthPx, geom.pillHeightPx).apply {
                topMargin = geom.pillGapPx
            },
        )

        container.addView(
            column,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        // Exact TOP|LEFT coordinates matching Stage 2's final frame (0 px shift) and flush at x = 0.
        val windowTopY = (geom.thumbTopPx - geom.windowPadPx).roundToInt().coerceAtLeast(0)

        val interactiveParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = 0
            y = windowTopY
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        try {
            wm.addView(container, interactiveParams)
            interactiveRoot = container
            interactiveContent = column
            // Remove full-screen transition view on the next frame so the handoff is seamless.
            container.postOnAnimation {
                if (transitionView === animViewToReplace) {
                    removeViewSafely(animViewToReplace)
                    transitionView = null
                }
            }
            scheduleAutoDismiss(AUTO_DISMISS_MS, geom)
        } catch (_: Exception) {
            cleanupNow()
        }
    }

    private fun createActionPill(
        text: String,
        widthPx: Int,
        heightPx: Int,
        enableMarquee: Boolean,
    ): TextView {
        val hPad = dp(PILL_HORIZONTAL_PADDING_DP).roundToInt()
        return TextView(context).apply {
            this.text = text
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, PILL_TEXT_SIZE_SP)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            isSingleLine = true
            setPadding(hPad, 0, hPad, 0)
            minWidth = widthPx
            minHeight = heightPx
            background = createPillBackground(
                fillColor = COLOR_SURFACE,
                radiusPx = heightPx / 2f,
            )
            if (enableMarquee) {
                ellipsize = TextUtils.TruncateAt.MARQUEE
                marqueeRepeatLimit = -1
                isHorizontalFadingEdgeEnabled = true
                setFadingEdgeLength(dp(PILL_FADE_LENGTH_DP).roundToInt())
                isSelected = true
            } else {
                ellipsize = TextUtils.TruncateAt.END
            }
        }
    }

    private fun createPillBackground(
        fillColor: Int,
        radiusPx: Float,
    ): RippleDrawable {
        val shape = GradientDrawable().apply {
            this.shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillColor)
        }
        val mask = GradientDrawable().apply {
            this.shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(Color.WHITE)
        }
        return RippleDrawable(
            ColorStateList.valueOf(Color.argb(52, 255, 255, 255)),
            shape,
            mask,
        )
    }

    private fun scheduleAutoDismiss(delayMs: Long, geom: PreviewGeometry) {
        cancelAutoDismissTimer()
        val runnable = Runnable { slideOutAndRemove(geom) }
        autoDismissRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelAutoDismissTimer() {
        autoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        autoDismissRunnable = null
    }

    private fun slideOutAndRemove(geom: PreviewGeometry) {
        if (isDismissing) return
        val content = interactiveContent
        if (content == null) {
            cleanupNow()
            return
        }
        isDismissing = true
        cancelAutoDismissTimer()
        val slideDistance = -(geom.leftMarginPx + max(geom.thumbWidthPx, geom.pillWidthPx) + geom.windowPadPx).toFloat()
        val gen = showGeneration
        content.animate()
            .translationX(slideDistance)
            .alpha(0.35f)
            .setDuration(EXIT_SLIDE_MS)
            .setInterpolator(AccelerateInterpolator(1.25f))
            .setListener(
                object : AnimatorListenerAdapter() {
                    private var finished = false

                    private fun finishOnce() {
                        if (finished) return
                        finished = true
                        if (showGeneration == gen) {
                            cleanupNow()
                        }
                    }

                    override fun onAnimationEnd(animation: Animator) = finishOnce()
                    override fun onAnimationCancel(animation: Animator) = finishOnce()
                },
            )
            .start()
    }

    private fun cleanupNow() {
        showGeneration++
        cancelAutoDismissTimer()
        isDismissing = false
        val dismissedCallback = activeOnDismissed
        activeOnDismissed = null
        transitionView?.let {
            it.cancelAnimation()
            removeViewSafely(it)
        }
        transitionView = null
        interactiveContent?.animate()?.setListener(null)?.cancel()
        interactiveContent = null
        interactiveRoot?.let {
            removeViewSafely(it)
        }
        interactiveRoot = null
        activeBitmap?.let { bmp ->
            if (!bmp.isRecycled) bmp.recycle()
        }
        activeBitmap = null
        dismissedCallback?.invoke()
    }

    private fun removeViewSafely(view: View) {
        try {
            windowManager?.removeViewImmediate(view)
        } catch (_: Exception) {}
    }

    private fun computeGeometry(
        screenW: Int,
        screenH: Int,
        bitmapW: Int,
        bitmapH: Int,
    ): PreviewGeometry {
        val aspect = bitmapW.toFloat() / bitmapH.toFloat()
        val isPortrait = screenH >= screenW
        // Measured from Find X9 Pro ColorOS 17 screen recordings (1272x2772 @ 476 dpi):
        // outer width 84 dp, border 4.25 dp, pill height 42 dp, card->pill gap 11 dp,
        // pill->pill gap 8 dp, left margin 16.3 dp, bottom margin 82 dp, radii 10.6 dp / 7.3 dp.
        val thumbBorder = dp(4.25f).roundToInt().coerceAtLeast(2)

        // Size the INNER bitmap rect to the exact screen aspect ratio first so there is zero
        // stretching during the shrink and zero snap/jitter on Stage 2 -> Stage 3 handoff.
        val innerW: Int
        val innerH: Int
        val thumbW: Int
        val thumbH: Int
        val pillW: Int

        if (isPortrait) {
            innerW = dp(75.5f).roundToInt()
            innerH = (innerW / aspect).roundToInt().coerceIn(dp(110f).roundToInt(), dp(196f).roundToInt())
            thumbW = innerW + thumbBorder * 2
            thumbH = innerH + thumbBorder * 2
            pillW = thumbW
        } else {
            innerH = dp(75.5f).roundToInt()
            innerW = (innerH * aspect).roundToInt().coerceIn(dp(110f).roundToInt(), dp(176f).roundToInt())
            thumbW = innerW + thumbBorder * 2
            thumbH = innerH + thumbBorder * 2
            pillW = max(thumbW, dp(104f).roundToInt())
        }

        val pillH = dp(42f).roundToInt()
        val cardToPillGap = dp(11f).roundToInt()
        val pillGap = dp(8f).roundToInt()
        val leftMargin = dp(16.3f).roundToInt()
        val bottomMargin = if (isPortrait) dp(82f).roundToInt() else dp(24f).roundToInt()
        val windowPad = dp(4f).roundToInt()
        val thumbOuterRadius = dp(10.6f)
        val thumbInnerRadius = dp(7.3f)

        val totalStackHeight = thumbH + cardToPillGap + pillH + pillGap + pillH
        val thumbLeft = leftMargin.toFloat()
        val thumbTop = (screenH - bottomMargin - totalStackHeight).coerceAtLeast(dp(24f).roundToInt()).toFloat()

        return PreviewGeometry(
            thumbLeftPx = thumbLeft,
            thumbTopPx = thumbTop,
            thumbWidthPx = thumbW,
            thumbHeightPx = thumbH,
            innerWidthPx = innerW,
            innerHeightPx = innerH,
            thumbBorderPx = thumbBorder,
            thumbOuterRadiusPx = thumbOuterRadius,
            thumbInnerRadiusPx = thumbInnerRadius,
            pillWidthPx = pillW,
            pillHeightPx = pillH,
            cardToPillGapPx = cardToPillGap,
            pillGapPx = pillGap,
            leftMarginPx = leftMargin,
            bottomMarginPx = bottomMargin,
            windowPadPx = windowPad,
        )
    }

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics)

    companion object {
        private const val AUTO_DISMISS_MS = 4_500L
        private const val POST_STORE_DISMISS_MS = 1_500L
        private const val EXIT_SLIDE_MS = 230L

        internal const val PILL_TEXT_SIZE_SP = 11.5f
        internal const val PILL_HORIZONTAL_PADDING_DP = 10f
        internal const val PILL_FADE_LENGTH_DP = 10f

        // Exact settled RGB (64, 64, 64) measured on both pure-white and pure-black recordings.
        internal val COLOR_SURFACE = Color.rgb(64, 64, 64)
        private val COLOR_PILL_STORED_FILL = Color.rgb(34, 74, 56)
    }
}

private data class PreviewGeometry(
    val thumbLeftPx: Float,
    val thumbTopPx: Float,
    val thumbWidthPx: Int,
    val thumbHeightPx: Int,
    val innerWidthPx: Int,
    val innerHeightPx: Int,
    val thumbBorderPx: Int,
    val thumbOuterRadiusPx: Float,
    val thumbInnerRadiusPx: Float,
    val pillWidthPx: Int,
    val pillHeightPx: Int,
    val cardToPillGapPx: Int,
    val pillGapPx: Int,
    val leftMarginPx: Int,
    val bottomMarginPx: Int,
    val windowPadPx: Int,
)

/**
 * Full-screen Stage 1 + Stage 2 transition Canvas calibrated to OPPO Find X9 Pro ColorOS 17:
 * - `0..117 ms`: Full-screen linear pure-black scrim (`0% -> 15%`), snapping cleanly off at `117 ms`.
 * - `117..417 ms`:
 *   - Full-screen captured screenshot card appears with a `15%` pure-white wash overlay, holds
 *     `10 ms`, then shrinks over `290 ms` (`PathInterpolator(0.10, 0.10, 0.10, 0.90)`) into the
 *     exact settled inner rect while the `#404040` border grows (`0 -> 4.25 dp`) and fades in
 *     (`0 -> 255`) and the white wash fades out (`15% -> 0%` over `220 ms`).
 *   - Stationary `#404040` action pills fade in on top of the shrinking card as a composited
 *     alpha layer (`117..417 ms`, `PathInterpolator(0.33, 0.10, 0.30, 1.0)`).
 */
private class ScreenshotTransitionView(
    context: Context,
    private val bitmap: Bitmap,
    private val screenW: Int,
    private val screenH: Int,
    private val screenCornerRadiusPx: Float,
    private val geom: PreviewGeometry,
) : View(context) {

    private val shrinkInterpolator = PathInterpolator(0.10f, 0.10f, 0.10f, 0.90f)
    private val washFadeInterpolator = PathInterpolator(0.10f, 0.0f, 0.10f, 0.80f)
    private val pillFadeInterpolator = PathInterpolator(0.33f, 0.10f, 0.30f, 1.0f)

    private val dimScrimPaint = Paint().apply {
        color = Color.BLACK
    }
    private val frameFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ScreenshotPreviewOverlay.COLOR_SURFACE
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val whiteWashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
    }
    private val pillFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ScreenshotPreviewOverlay.COLOR_SURFACE
    }
    private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            ScreenshotPreviewOverlay.PILL_TEXT_SIZE_SP,
            resources.displayMetrics,
        )
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }

    private val fullRect = RectF(0f, 0f, screenW.toFloat(), screenH.toFloat())
    private val outerRect = RectF()
    private val innerRect = RectF()
    private val pillRect = RectF()
    private val clipPath = Path()
    private val pillHPadPx = dp(ScreenshotPreviewOverlay.PILL_HORIZONTAL_PADDING_DP)
    private val pillFadeLenPx = dp(ScreenshotPreviewOverlay.PILL_FADE_LENGTH_DP)

    private val endInnerLeft = geom.thumbLeftPx + geom.thumbBorderPx
    private val endInnerTop = geom.thumbTopPx + geom.thumbBorderPx
    private val endInnerRight = endInnerLeft + geom.innerWidthPx
    private val endInnerBottom = endInnerTop + geom.innerHeightPx

    private val pill1Top = geom.thumbTopPx + geom.thumbHeightPx + geom.cardToPillGapPx
    private val pill2Top = pill1Top + geom.pillHeightPx + geom.pillGapPx
    private val pillRadiusPx = geom.pillHeightPx / 2f
    private val pillsLayerBounds = RectF(
        geom.thumbLeftPx - 2f,
        pill1Top - 2f,
        geom.thumbLeftPx + geom.pillWidthPx + 2f,
        pill2Top + geom.pillHeightPx + 2f,
    )

    private var elapsedMs = 0f
    private var animator: ValueAnimator? = null

    fun startAnimation(onSettled: () -> Unit) {
        cancelAnimation()
        animator = ValueAnimator.ofFloat(0f, TOTAL_DURATION_MS).apply {
            duration = TOTAL_DURATION_MS.toLong()
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                elapsedMs = anim.animatedValue as Float
                invalidate()
            }
            addListener(
                object : AnimatorListenerAdapter() {
                    private var cancelled = false

                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        if (!cancelled) {
                            onSettled()
                        }
                    }
                },
            )
            start()
        }
    }

    fun cancelAnimation() {
        animator?.cancel()
        animator = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // Phase 1: Full-screen linear pure-black dim (0..117 ms, 0% -> 15%), then snaps off.
        if (elapsedMs < DIM_DURATION_MS) {
            val dimT = (elapsedMs / DIM_DURATION_MS).coerceIn(0f, 1f)
            dimScrimPaint.alpha = (dimT * MAX_DIM_ALPHA * 255f).roundToInt().coerceIn(0, 255)
            canvas.drawRect(fullRect, dimScrimPaint)
            return
        }

        // Phase 2: White-washed full-screen screenshot card shrinking into bottom-left corner
        // while stationary action pills fade in on top.
        val phase2Ms = (elapsedMs - DIM_DURATION_MS).coerceAtLeast(0f)
        val shrinkRaw = ((phase2Ms - SHRINK_HOLD_MS) / SHRINK_DURATION_MS).coerceIn(0f, 1f)
        val t = shrinkInterpolator.getInterpolation(shrinkRaw)

        // Interpolate the INNER image rect directly so aspect ratio stays 100% constant every frame.
        val curInnerLeft = lerp(0f, endInnerLeft, t)
        val curInnerTop = lerp(0f, endInnerTop, t)
        val curInnerRight = lerp(screenW.toFloat(), endInnerRight, t)
        val curInnerBottom = lerp(screenH.toFloat(), endInnerBottom, t)
        val curBorder = lerp(0f, geom.thumbBorderPx.toFloat(), t)
        val curInnerR = lerp(screenCornerRadiusPx, geom.thumbInnerRadiusPx, t)
        val curOuterR = lerp(screenCornerRadiusPx, geom.thumbOuterRadiusPx, t)

        innerRect.set(curInnerLeft, curInnerTop, curInnerRight, curInnerBottom)
        outerRect.set(
            curInnerLeft - curBorder,
            curInnerTop - curBorder,
            curInnerRight + curBorder,
            curInnerBottom + curBorder,
        )

        // 1. Matte #404040 border frame growing from 0 -> 4.25 dp and fading in 0 -> 255 with t
        val borderAlpha = (t * 255f).roundToInt().coerceIn(0, 255)
        if (curBorder > 0.25f && borderAlpha > 0) {
            frameFillPaint.alpha = borderAlpha
            canvas.drawRoundRect(outerRect, curOuterR, curOuterR, frameFillPaint)
        }

        // 2. Clipped full-contrast screenshot bitmap
        if (!bitmap.isRecycled) {
            canvas.save()
            clipPath.reset()
            clipPath.addRoundRect(innerRect, curInnerR, curInnerR, Path.Direction.CW)
            canvas.clipPath(clipPath)
            canvas.drawBitmap(bitmap, null, innerRect, bitmapPaint)
            canvas.restore()
        }

        // 3. Pure-white wash overlay (15% -> 0% over 220 ms) lifting black levels on the card
        val washRaw = ((phase2Ms - SHRINK_HOLD_MS) / WASH_FADE_DURATION_MS).coerceIn(0f, 1f)
        val washAlpha = (MAX_WASH_ALPHA * (1f - washFadeInterpolator.getInterpolation(washRaw)) * 255f)
            .roundToInt()
            .coerceIn(0, 255)
        if (washAlpha > 0) {
            whiteWashPaint.alpha = washAlpha
            canvas.drawRoundRect(outerRect, curOuterR, curOuterR, whiteWashPaint)
        }

        // 4. Stationary action pills composited ON TOP of the shrinking card via group alpha
        val pillRaw = (phase2Ms / PILL_FADE_DURATION_MS).coerceIn(0f, 1f)
        val pillAlpha = (pillFadeInterpolator.getInterpolation(pillRaw) * 255f)
            .roundToInt()
            .coerceIn(0, 255)
        if (pillAlpha > 0) {
            val layer = canvas.saveLayerAlpha(pillsLayerBounds, pillAlpha)
            drawPillPlaceholder(
                canvas,
                geom.thumbLeftPx,
                pill1Top,
                geom.pillWidthPx.toFloat(),
                geom.pillHeightPx.toFloat(),
                pillRadiusPx,
                "Store in Timeline",
            )
            drawPillPlaceholder(
                canvas,
                geom.thumbLeftPx,
                pill2Top,
                geom.pillWidthPx.toFloat(),
                geom.pillHeightPx.toFloat(),
                pillRadiusPx,
                "Share",
            )
            canvas.restoreToCount(layer)
        }
    }

    private fun drawPillPlaceholder(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        radius: Float,
        label: String,
    ) {
        pillRect.set(left, top, left + width, top + height)
        canvas.drawRoundRect(pillRect, radius, radius, pillFillPaint)

        val fm = pillTextPaint.fontMetrics
        val textY = pillRect.centerY() - (fm.ascent + fm.descent) / 2f
        val contentLeft = left + pillHPadPx
        val contentRight = left + width - pillHPadPx
        val availableWidth = (contentRight - contentLeft).coerceAtLeast(1f)
        val measuredWidth = pillTextPaint.measureText(label)

        if (measuredWidth > availableWidth) {
            val fadeStart = (contentRight - pillFadeLenPx).coerceAtLeast(contentLeft)
            pillTextPaint.textAlign = Paint.Align.LEFT
            pillTextPaint.alpha = 255
            pillTextPaint.shader = LinearGradient(
                fadeStart,
                0f,
                contentRight,
                0f,
                Color.WHITE,
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP,
            )
            canvas.save()
            canvas.clipRect(contentLeft, top, contentRight, top + height)
            canvas.drawText(label, contentLeft, textY, pillTextPaint)
            canvas.restore()
            pillTextPaint.shader = null
        } else {
            pillTextPaint.shader = null
            pillTextPaint.textAlign = Paint.Align.CENTER
            pillTextPaint.alpha = 255
            canvas.drawText(label, pillRect.centerX(), textY, pillTextPaint)
        }
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    companion object {
        private const val DIM_DURATION_MS = 117f
        private const val SHRINK_HOLD_MS = 10f
        private const val SHRINK_DURATION_MS = 290f
        private const val WASH_FADE_DURATION_MS = 220f
        private const val PILL_FADE_DURATION_MS = 300f
        private const val TOTAL_DURATION_MS = DIM_DURATION_MS + PILL_FADE_DURATION_MS // 417 ms

        private const val MAX_DIM_ALPHA = 0.15f
        private const val MAX_WASH_ALPHA = 0.15f
    }
}

/**
 * Container for the settled bottom-left preview stack pinned flush to `x = 0` so both auto-dismiss
 * and left-swipe gestures slide [dragTarget] all the way past the physical left bezel without clipping.
 */
private class SwipeDismissPreviewContainer(
    context: Context,
    private val dragTarget: View,
    private val exitSlideDistancePx: Float,
    private val isDismissingProvider: () -> Boolean,
    private val onTouchOutside: () -> Unit,
    private val onSwipeDismissStart: () -> Unit,
    private val onSwipeDismissed: () -> Unit,
    private val onUserInteractionStart: () -> Unit,
    private val onUserInteractionReset: () -> Unit,
) : FrameLayout(context) {

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downRawX = 0f
    private var downRawY = 0f
    private var isDragging = false
    private var velocityTracker: VelocityTracker? = null

    init {
        clipChildren = false
        clipToPadding = false
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (isDismissingProvider()) {
            return true
        }
        if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
            onTouchOutside()
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                isDragging = false
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain()?.apply { addMovement(ev) }
                onUserInteractionStart()
            }

            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (dx < -touchSlop && abs(dx) > abs(dy) * 1.15f) {
                    isDragging = true
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                velocityTracker?.recycle()
                velocityTracker = null
                if (!isDragging) {
                    onUserInteractionReset()
                }
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
            onTouchOutside()
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(event)
                val dx = (event.rawX - downRawX).coerceAtMost(0f)
                dragTarget.translationX = dx
                val w = exitSlideDistancePx.coerceAtLeast(1f)
                dragTarget.alpha = (1f - (-dx / (w * 1.35f))).coerceIn(0.35f, 1f)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                velocityTracker?.addMovement(event)
                velocityTracker?.computeCurrentVelocity(1000)
                val vx = velocityTracker?.xVelocity ?: 0f
                velocityTracker?.recycle()
                velocityTracker = null
                isDragging = false

                val shouldDismiss = dragTarget.translationX < -exitSlideDistancePx * 0.25f || vx < -500f
                if (shouldDismiss) {
                    onSwipeDismissStart()
                    dragTarget.animate()
                        .translationX(-exitSlideDistancePx)
                        .alpha(0.35f)
                        .setDuration(180L)
                        .setInterpolator(AccelerateInterpolator(1.2f))
                        .setListener(
                            object : AnimatorListenerAdapter() {
                                private var finished = false
                                private fun finishOnce() {
                                    if (finished) return
                                    finished = true
                                    onSwipeDismissed()
                                }
                                override fun onAnimationEnd(animation: Animator) = finishOnce()
                                override fun onAnimationCancel(animation: Animator) = finishOnce()
                            },
                        )
                        .start()
                } else {
                    dragTarget.animate()
                        .translationX(0f)
                        .alpha(1f)
                        .setDuration(200L)
                        .setInterpolator(OvershootInterpolator(0.9f))
                        .setListener(null)
                        .start()
                    onUserInteractionReset()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
