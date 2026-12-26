package uk.usyless.usysnap.snapkey

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrixColorFilter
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
 * ColorOS-inspired screenshot capture animation & interactive bottom-left floating preview
 * rendered via [WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY] (zero extra permissions):
 *
 * 1. Full-screen subtle grey capture pulse clipped to the Find X9 Pro's hardware display corner radius.
 * 2. Smooth aspect-locked border-framed shrink from full-screen into the bottom-left corner matching
 *    the phone's exact screen aspect ratio, with two dark translucent pills fading in underneath:
 *    - "Store in Timeline" (marquee pill, opt-in Timeline storage)
 *    - "Share"
 * 3. Settles in a flush-left (`x = 0`) touchable overlay window for 4.5 seconds before sliding
 *    cleanly off the physical left bezel, dismissing early on any outside touch
 *    (`FLAG_WATCH_OUTSIDE_TOUCH`) or a left swipe.
 */
class ScreenshotPreviewOverlay(private val context: Context) {

    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var transitionView: ScreenshotTransitionView? = null
    private var interactiveRoot: SwipeDismissPreviewContainer? = null
    private var interactiveContent: View? = null
    private var activeBitmap: Bitmap? = null
    private var autoDismissRunnable: Runnable? = null
    private var isDismissing = false

    fun show(
        previewBitmap: Bitmap,
        fullScreenWidth: Int,
        fullScreenHeight: Int,
        onTapPreview: () -> Unit,
        onTapStoreInTimeline: (onResult: (Boolean) -> Unit) -> Unit,
        onTapShare: () -> Unit,
    ) {
        mainHandler.post {
            cleanupNow()

            val wm = windowManager ?: run {
                previewBitmap.recycle()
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
            isDismissing = false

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
                gravity = Gravity.TOP or Gravity.START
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
                    if (transitionView !== animView) return@startAnimation
                    attachInteractiveOverlay(
                        wm = wm,
                        animViewToReplace = animView,
                        previewBitmap = previewBitmap,
                        geom = geom,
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
        onTapPreview: () -> Unit,
        onTapStoreInTimeline: (onResult: (Boolean) -> Unit) -> Unit,
        onTapShare: () -> Unit,
    ) {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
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
            onTouchOutside = { slideOutAndRemove(geom) },
            onSwipeDismissed = { cleanupNow() },
            onUserInteractionStart = { cancelAutoDismissTimer() },
            onUserInteractionReset = { scheduleAutoDismiss(AUTO_DISMISS_MS, geom) },
        )

        // 1. Framed screenshot thumbnail matching ColorOS subtle matte dark bezel
        val borderPx = geom.thumbBorderPx
        val outerRadius = geom.thumbOuterRadiusPx
        val innerRadius = geom.thumbInnerRadiusPx

        val thumbFrame = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = outerRadius
                setColor(COLOR_THUMB_FRAME)
                setStroke(dp(0.6f).roundToInt().coerceAtLeast(1), COLOR_THUMB_RIM)
            }
            elevation = dp(4f)
            setPadding(borderPx, borderPx, borderPx, borderPx)
            isClickable = true
            isFocusable = false
            setOnClickListener {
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
            if (stored || storing) return@setOnClickListener
            storing = true
            cancelAutoDismissTimer()
            storePill.text = "Storing…"
            onTapStoreInTimeline { ok ->
                storing = false
                if (ok) {
                    stored = true
                    storePill.text = "Stored ✓"
                    storePill.background = createPillBackground(
                        fillColor = COLOR_PILL_STORED_FILL,
                        strokeColor = COLOR_PILL_STORED_STROKE,
                        radiusPx = geom.pillHeightPx / 2f,
                    )
                    scheduleAutoDismiss(POST_STORE_DISMISS_MS, geom)
                } else {
                    storePill.text = "Store in Timeline"
                    scheduleAutoDismiss(AUTO_DISMISS_MS, geom)
                }
            }
        }
        column.addView(
            storePill,
            LinearLayout.LayoutParams(geom.pillWidthPx, geom.pillHeightPx).apply {
                topMargin = geom.pillGapPx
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

        // Exact TOP|START coordinates matching Stage 2's final frame (0 px shift) and flush at x = 0.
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
            gravity = Gravity.TOP or Gravity.START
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
        val hPad = dp(10f).roundToInt()
        return TextView(context).apply {
            this.text = text
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            isSingleLine = true
            setPadding(hPad, 0, hPad, 0)
            minWidth = widthPx
            minHeight = heightPx
            elevation = dp(3f)
            background = createPillBackground(
                fillColor = COLOR_PILL_FILL,
                strokeColor = COLOR_PILL_STROKE,
                radiusPx = heightPx / 2f,
            )
            if (enableMarquee) {
                ellipsize = TextUtils.TruncateAt.MARQUEE
                marqueeRepeatLimit = -1
                isHorizontalFadingEdgeEnabled = true
                setFadingEdgeLength(dp(10f).roundToInt())
                isSelected = true
            } else {
                ellipsize = TextUtils.TruncateAt.END
            }
        }
    }

    private fun createPillBackground(
        fillColor: Int,
        strokeColor: Int,
        radiusPx: Float,
    ): RippleDrawable {
        val shape = GradientDrawable().apply {
            this.shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillColor)
            setStroke(dp(0.6f).roundToInt().coerceAtLeast(1), strokeColor)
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
        content.animate()
            .translationX(slideDistance)
            .alpha(0.35f)
            .setDuration(EXIT_SLIDE_MS)
            .setInterpolator(AccelerateInterpolator(1.25f))
            .setListener(
                object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        cleanupNow()
                    }

                    override fun onAnimationCancel(animation: Animator) {
                        cleanupNow()
                    }
                },
            )
            .start()
    }

    private fun cleanupNow() {
        cancelAutoDismissTimer()
        isDismissing = false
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
        val thumbBorder = dp(3.0f).roundToInt().coerceAtLeast(2)

        // Size the INNER bitmap rect to the exact screen aspect ratio first so there is zero
        // stretching during the shrink and zero snap/jitter on Stage 2 -> Stage 3 handoff.
        val innerW: Int
        val innerH: Int
        val thumbW: Int
        val thumbH: Int
        val pillW: Int

        if (isPortrait) {
            innerW = dp(78f).roundToInt()
            innerH = (innerW / aspect).roundToInt().coerceIn(dp(110f).roundToInt(), dp(196f).roundToInt())
            thumbW = innerW + thumbBorder * 2
            thumbH = innerH + thumbBorder * 2
            pillW = thumbW
        } else {
            innerH = dp(78f).roundToInt()
            innerW = (innerH * aspect).roundToInt().coerceIn(dp(110f).roundToInt(), dp(176f).roundToInt())
            thumbW = innerW + thumbBorder * 2
            thumbH = innerH + thumbBorder * 2
            pillW = max(thumbW, dp(104f).roundToInt())
        }

        val pillH = dp(40f).roundToInt()
        val pillGap = dp(10f).roundToInt()
        val leftMargin = dp(16f).roundToInt()
        val bottomMargin = dp(38f).roundToInt()
        val windowPad = dp(8f).roundToInt()
        val thumbOuterRadius = dp(13.5f)
        val thumbInnerRadius = (thumbOuterRadius - thumbBorder).coerceAtLeast(dp(6f))

        val totalStackHeight = thumbH + pillGap + pillH + pillGap + pillH
        val thumbLeft = leftMargin.toFloat()
        val thumbTop = (screenH - bottomMargin - totalStackHeight).toFloat().coerceAtLeast(dp(24f))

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

        private val COLOR_THUMB_FRAME = Color.parseColor("#343436")
        private val COLOR_THUMB_RIM = Color.argb(26, 255, 255, 255)
        private val COLOR_PILL_FILL = Color.argb(236, 38, 38, 40)
        private val COLOR_PILL_STROKE = Color.argb(22, 255, 255, 255)
        private val COLOR_PILL_STORED_FILL = Color.argb(242, 34, 74, 56)
        private val COLOR_PILL_STORED_STROKE = Color.argb(48, 134, 239, 172)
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
    val pillGapPx: Int,
    val leftMarginPx: Int,
    val bottomMarginPx: Int,
    val windowPadPx: Int,
)

/**
 * Full-screen Stage 1 + Stage 2 transition Canvas:
 * - 0..145 ms: subtle neutral grey capture pulse clipped to the display's hardware corner radius.
 * - 75..420 ms: aspect-locked shrink of the inner bitmap from full-screen `[0, 0, screenW, screenH]`
 *   down to the exact settled inner rect `(innerLeft, innerTop, innerWidth, innerHeight)` with the
 *   matte charcoal frame expanding smoothly around it and the two pills fading into place beneath.
 */
private class ScreenshotTransitionView(
    context: Context,
    private val bitmap: Bitmap,
    private val screenW: Int,
    private val screenH: Int,
    private val screenCornerRadiusPx: Float,
    private val geom: PreviewGeometry,
) : View(context) {

    private val shrinkInterpolator = PathInterpolator(0.18f, 0.90f, 0.22f, 1.0f)

    private val flashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#808080")
    }
    private val frameFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#343436")
    }
    private val frameRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(0.6f)
        color = Color.argb(26, 255, 255, 255)
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val pillFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(236, 38, 38, 40)
    }
    private val pillStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(0.6f)
        color = Color.argb(22, 255, 255, 255)
    }
    private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            12.5f,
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
    private val contrastMatrixValues = FloatArray(20)
    private val pillHPadPx = dp(10f)
    private val pillFadeLenPx = dp(10f)

    private val endInnerLeft = geom.thumbLeftPx + geom.thumbBorderPx
    private val endInnerTop = geom.thumbTopPx + geom.thumbBorderPx
    private val endInnerRight = endInnerLeft + geom.innerWidthPx
    private val endInnerBottom = endInnerTop + geom.innerHeightPx

    private var elapsedMs = 0f
    private var animator: ValueAnimator? = null

    fun startAnimation(onSettled: () -> Unit) {
        cancelAnimation()
        animator = ValueAnimator.ofFloat(0f, TOTAL_DURATION_MS).apply {
            duration = TOTAL_DURATION_MS.toLong()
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

        // 1. Subtle neutral grey screen pulse (0..145 ms)
        if (elapsedMs < FLASH_END_MS) {
            val flashAlpha = if (elapsedMs <= FLASH_PEAK_MS) {
                (elapsedMs / FLASH_PEAK_MS).coerceIn(0f, 1f)
            } else {
                (1f - (elapsedMs - FLASH_PEAK_MS) / (FLASH_END_MS - FLASH_PEAK_MS)).coerceIn(0f, 1f)
            }
            flashPaint.alpha = (flashAlpha * 60f).roundToInt().coerceIn(0, 60)
            canvas.drawRoundRect(fullRect, screenCornerRadiusPx, screenCornerRadiusPx, flashPaint)
        }

        // 2. Aspect-locked screenshot shrinking into bottom-left corner (75..420 ms)
        if (elapsedMs >= SHRINK_START_MS) {
            val rawT = ((elapsedMs - SHRINK_START_MS) / (TOTAL_DURATION_MS - SHRINK_START_MS))
                .coerceIn(0f, 1f)
            val t = shrinkInterpolator.getInterpolation(rawT)

            // Interpolate the INNER image rect directly so aspect ratio stays 100% constant every frame.
            val curInnerLeft = lerp(0f, endInnerLeft, t)
            val curInnerTop = lerp(0f, endInnerTop, t)
            val curInnerRight = lerp(screenW.toFloat(), endInnerRight, t)
            val curInnerBottom = lerp(screenH.toFloat(), endInnerBottom, t)
            val curBorder = lerp(0f, geom.thumbBorderPx.toFloat(), t)
            val curInnerR = lerp(screenCornerRadiusPx, geom.thumbInnerRadiusPx, t)
            val curOuterR = curInnerR + curBorder

            innerRect.set(curInnerLeft, curInnerTop, curInnerRight, curInnerBottom)
            outerRect.set(
                curInnerLeft - curBorder,
                curInnerTop - curBorder,
                curInnerRight + curBorder,
                curInnerBottom + curBorder,
            )

            // Draw pills fading in smoothly underneath during the second half of shrink
            if (rawT > 0.35f) {
                val pillT = ((rawT - 0.35f) / 0.65f).coerceIn(0f, 1f)
                val pillAlpha = (pillT * 236f).roundToInt().coerceIn(0, 236)
                val strokeAlpha = (pillT * 22f).roundToInt().coerceIn(0, 22)
                val textAlpha = (pillT * 255f).roundToInt().coerceIn(0, 255)
                val slideUp = (1f - pillT) * dp(10f)

                pillFillPaint.alpha = pillAlpha
                pillStrokePaint.alpha = strokeAlpha
                pillTextPaint.alpha = textAlpha

                val pill1Top = geom.thumbTopPx + geom.thumbHeightPx + geom.pillGapPx + slideUp
                val pill2Top = pill1Top + geom.pillHeightPx + geom.pillGapPx
                val pillR = geom.pillHeightPx / 2f

                drawPillPlaceholder(
                    canvas,
                    geom.thumbLeftPx,
                    pill1Top,
                    geom.pillWidthPx.toFloat(),
                    geom.pillHeightPx.toFloat(),
                    pillR,
                    "Store in Timeline",
                    textAlpha,
                )
                drawPillPlaceholder(
                    canvas,
                    geom.thumbLeftPx,
                    pill2Top,
                    geom.pillWidthPx.toFloat(),
                    geom.pillHeightPx.toFloat(),
                    pillR,
                    "Share",
                    textAlpha,
                )
            }

            // Ramp contrast from soft low-contrast (0.45) up to normal (1.0) as it settles into the corner
            val contrast = lerp(MIN_SHRINK_CONTRAST, 1f, t)
            if (contrast < 0.995f) {
                val translate = 128f * (1f - contrast)
                val m = contrastMatrixValues
                m.fill(0f)
                m[0] = contrast; m[4] = translate
                m[6] = contrast; m[9] = translate
                m[12] = contrast; m[14] = translate
                m[18] = 1f
                bitmapPaint.colorFilter = ColorMatrixColorFilter(m)
            } else {
                bitmapPaint.colorFilter = null
            }

            // Draw rounded matte dark border frame + clipped screenshot bitmap
            if (curBorder > 0.5f) {
                canvas.drawRoundRect(outerRect, curOuterR, curOuterR, frameFillPaint)
            }
            if (!bitmap.isRecycled) {
                canvas.save()
                clipPath.reset()
                clipPath.addRoundRect(innerRect, curInnerR, curInnerR, Path.Direction.CW)
                canvas.clipPath(clipPath)
                canvas.drawBitmap(bitmap, null, innerRect, bitmapPaint)
                canvas.restore()
            }
            if (curBorder > 0.5f) {
                canvas.drawRoundRect(outerRect, curOuterR, curOuterR, frameRimPaint)
            }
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
        textAlpha: Int,
    ) {
        pillRect.set(left, top, left + width, top + height)
        canvas.drawRoundRect(pillRect, radius, radius, pillFillPaint)
        canvas.drawRoundRect(pillRect, radius, radius, pillStrokePaint)

        val fm = pillTextPaint.fontMetrics
        val textY = pillRect.centerY() - (fm.ascent + fm.descent) / 2f
        val contentLeft = left + pillHPadPx
        val contentRight = left + width - pillHPadPx
        val availableWidth = (contentRight - contentLeft).coerceAtLeast(1f)
        val measuredWidth = pillTextPaint.measureText(label)

        if (measuredWidth > availableWidth) {
            val fadeStart = (contentRight - pillFadeLenPx).coerceAtLeast(contentLeft)
            val solidColor = Color.argb(textAlpha, 255, 255, 255)
            val clearColor = Color.argb(0, 255, 255, 255)
            pillTextPaint.textAlign = Paint.Align.LEFT
            pillTextPaint.shader = LinearGradient(
                fadeStart,
                0f,
                contentRight,
                0f,
                solidColor,
                clearColor,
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
            pillTextPaint.alpha = textAlpha
            canvas.drawText(label, pillRect.centerX(), textY, pillTextPaint)
        }
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    companion object {
        private const val FLASH_PEAK_MS = 55f
        private const val FLASH_END_MS = 145f
        private const val SHRINK_START_MS = 75f
        private const val TOTAL_DURATION_MS = 420f
        private const val MIN_SHRINK_CONTRAST = 0.45f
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
    private val onTouchOutside: () -> Unit,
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
                    dragTarget.animate()
                        .translationX(-exitSlideDistancePx)
                        .alpha(0.35f)
                        .setDuration(180L)
                        .setInterpolator(AccelerateInterpolator(1.2f))
                        .setListener(
                            object : AnimatorListenerAdapter() {
                                override fun onAnimationEnd(animation: Animator) = onSwipeDismissed()
                                override fun onAnimationCancel(animation: Animator) = onSwipeDismissed()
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
