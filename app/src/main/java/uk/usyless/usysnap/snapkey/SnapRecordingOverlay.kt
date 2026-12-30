package uk.usyless.usysnap.snapkey

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.OvershootInterpolator
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Hardware-aligned recording indicator pill displayed flush against the OPPO Find X9 Pro's
 * physical left-edge Snap Key using [WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY]
 * (zero extra permissions — no SYSTEM_ALERT_WINDOW needed, works over lock screen).
 *
 * Physical calibration for OPPO Find X9 Pro (verified by close-up hardware measurement at 476 dpi):
 * - At 0.223f + 1.0 dp offset with a 40 dp visible pill (447 photo-px), the physical Snap Key
 *   spanned 507 photo-px (+35 px top gap, +25 px bottom gap):
 *   -> true Snap Key height = 40 * (507 / 447) ≈ 45.4 dp -> visible pill height set to 45.5 dp
 *      (53.5 dp window with 4 dp top/bottom shadow padding) to span the full physical button.
 *   -> true Snap Key vertical center = 0.223f + 0.55 dp / 931.8 dp ≈ 0.2236f from screen top.
 */
class SnapRecordingOverlay(private val context: Context) {

    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var pillView: RecordingPillView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var isShowing = false
    private var isPreviewMode = false
    private var previewDismissRunnable: Runnable? = null

    fun showOrUpdateRecording(
        elapsedMs: Long,
        amplitude: Float,
        verticalOffsetDp: Int,
    ) {
        mainHandler.post {
            cancelPreviewTimer()
            isPreviewMode = false
            ensureAttached(verticalOffsetDp)
            pillView?.updateLive(elapsedMs = elapsedMs, amplitude = amplitude, preview = false)
        }
    }

    fun hideRecording() {
        mainHandler.post {
            if (isPreviewMode) return@post
            detachWithAnimation()
        }
    }

    fun showPreview(verticalOffsetDp: Int, durationMs: Long = 3_000L) {
        mainHandler.post {
            cancelPreviewTimer()
            isPreviewMode = true
            ensureAttached(verticalOffsetDp)
            updatePosition(verticalOffsetDp)
            pillView?.updateLive(elapsedMs = 0L, amplitude = 0.55f, preview = true)
            val dismiss = Runnable {
                isPreviewMode = false
                detachWithAnimation()
            }
            previewDismissRunnable = dismiss
            mainHandler.postDelayed(dismiss, durationMs)
        }
    }

    fun updateOffsetWhileVisible(verticalOffsetDp: Int) {
        mainHandler.post {
            if (!isShowing) return@post
            updatePosition(verticalOffsetDp)
        }
    }

    fun destroy() {
        mainHandler.post {
            cancelPreviewTimer()
            isPreviewMode = false
            removeImmediately()
        }
    }

    private fun cancelPreviewTimer() {
        previewDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        previewDismissRunnable = null
    }

    private fun ensureAttached(verticalOffsetDp: Int) {
        val wm = windowManager ?: return
        if (isShowing && pillView != null) return

        val dockEdge = currentDockEdge()
        val view = RecordingPillView(context, dockEdge)
        val params = buildLayoutParams(dockEdge, verticalOffsetDp, view.pillWidthPx, view.pillHeightPx)

        try {
            wm.addView(view, params)
            pillView = view
            layoutParams = params
            isShowing = true
            view.startAnimations()
            view.animateEnter()
        } catch (_: Exception) {
            pillView = null
            layoutParams = null
            isShowing = false
        }
    }

    private fun updatePosition(verticalOffsetDp: Int) {
        val wm = windowManager ?: return
        val view = pillView ?: return
        val dockEdge = currentDockEdge()
        val params = buildLayoutParams(dockEdge, verticalOffsetDp, view.pillWidthPx, view.pillHeightPx)
        layoutParams = params
        try {
            wm.updateViewLayout(view, params)
        } catch (_: Exception) {}
    }

    private fun detachWithAnimation() {
        val view = pillView ?: return
        if (!isShowing) return
        isShowing = false
        view.animateExit {
            removeViewSafely(view)
            if (pillView === view) {
                pillView = null
                layoutParams = null
            }
        }
    }

    private fun removeImmediately() {
        val view = pillView ?: return
        isShowing = false
        view.stopAnimations()
        removeViewSafely(view)
        pillView = null
        layoutParams = null
    }

    private fun removeViewSafely(view: View) {
        try {
            windowManager?.removeViewImmediate(view)
        } catch (_: Exception) {}
    }

    private fun currentDockEdge(): DockEdge {
        val rotation = try {
            context.display.rotation
        } catch (_: Exception) {
            Surface.ROTATION_0
        }
        return when (rotation) {
            Surface.ROTATION_90 -> DockEdge.BOTTOM
            Surface.ROTATION_180 -> DockEdge.RIGHT
            Surface.ROTATION_270 -> DockEdge.TOP
            else -> DockEdge.LEFT
        }
    }

    private fun buildLayoutParams(
        dockEdge: DockEdge,
        verticalOffsetDp: Int,
        pillWidthPx: Int,
        pillHeightPx: Int,
    ): WindowManager.LayoutParams {
        val bounds = windowManager?.currentWindowMetrics?.bounds
        val screenW = bounds?.width() ?: 1272
        val screenH = bounds?.height() ?: 2772
        val offsetPx = dpToPx(verticalOffsetDp.toFloat()).roundToInt()

        val gravity: Int
        val x: Int
        val y: Int

        when (dockEdge) {
            DockEdge.LEFT -> {
                gravity = Gravity.TOP or Gravity.LEFT
                x = 0
                val centerY = (screenH * SNAP_KEY_CENTER_SCREEN_FRACTION).roundToInt() + offsetPx
                y = (centerY - pillHeightPx / 2).coerceIn(0, (screenH - pillHeightPx).coerceAtLeast(0))
            }
            DockEdge.RIGHT -> {
                gravity = Gravity.BOTTOM or Gravity.RIGHT
                x = 0
                val centerFromBottom = (screenH * SNAP_KEY_CENTER_SCREEN_FRACTION).roundToInt() + offsetPx
                y = (centerFromBottom - pillHeightPx / 2).coerceIn(0, (screenH - pillHeightPx).coerceAtLeast(0))
            }
            DockEdge.BOTTOM -> {
                gravity = Gravity.BOTTOM or Gravity.LEFT
                val centerX = (screenW * SNAP_KEY_CENTER_SCREEN_FRACTION).roundToInt() + offsetPx
                x = (centerX - pillWidthPx / 2).coerceIn(0, (screenW - pillWidthPx).coerceAtLeast(0))
                y = 0
            }
            DockEdge.TOP -> {
                gravity = Gravity.TOP or Gravity.RIGHT
                val centerFromRight = (screenW * SNAP_KEY_CENTER_SCREEN_FRACTION).roundToInt() + offsetPx
                x = (centerFromRight - pillWidthPx / 2).coerceIn(0, (screenW - pillWidthPx).coerceAtLeast(0))
                y = 0
            }
        }

        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

        return WindowManager.LayoutParams(
            pillWidthPx,
            pillHeightPx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            this.gravity = gravity
            this.x = x
            this.y = y
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }

    private fun dpToPx(dp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, context.resources.displayMetrics)

    companion object {
        /**
         * Center of the physical Snap Key on the OPPO Find X9 Pro expressed as a fraction
         * of the active display height (verified by direct photo measurement of the popup
         * against the physical 507-px Snap Key span).
         */
        const val SNAP_KEY_CENTER_SCREEN_FRACTION = 0.2236f
    }
}

private enum class DockEdge {
    LEFT,
    RIGHT,
    TOP,
    BOTTOM,
}

/**
 * Lightweight 120Hz-friendly custom Canvas pill docked flush to the Snap Key bezel edge.
 * Renders Material You dynamic surface colors, a breathing live recording dot,
 * 5 real-time audio level equalizer bars, and a crisp elapsed timer.
 */
private class RecordingPillView(
    context: Context,
    private val dockEdge: DockEdge,
) : View(context) {

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    val pillWidthPx: Int = dp(144f).roundToInt()
    // 45.5 dp visible pill + 4 dp top/bottom shadow padding = 53.5 dp window height
    // Matches the full physical height of the OPPO Find X9 Pro Snap Key (~45.4 dp)
    val pillHeightPx: Int = dp(53.5f).roundToInt()

    private val isDarkTheme: Boolean
        get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private val surfaceColor: Int
    private val borderColor: Int
    private val barColor: Int
    private val textColor: Int
    private val recRedColor: Int = Color.parseColor("#FF453A")

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dotHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val bgPath = Path()
    private val bgRect = RectF()
    private val barRect = RectF()

    private var phase: Float = 0f
    private var targetAmplitude: Float = 0.15f
    private var smoothedAmplitude: Float = 0.15f
    private var elapsedMs: Long = 0L
    private var isPreview: Boolean = false

    private var pulseAnimator: ValueAnimator? = null

    init {
        surfaceColor = if (isDarkTheme) {
            resolveColor(android.R.color.system_neutral1_900, Color.parseColor("#1A1C1B"))
        } else {
            resolveColor(android.R.color.system_neutral1_50, Color.parseColor("#F7FAF8"))
        }
        borderColor = if (isDarkTheme) {
            resolveColor(android.R.color.system_accent1_400, Color.parseColor("#5CD4AA"))
        } else {
            resolveColor(android.R.color.system_accent1_600, Color.parseColor("#006B50"))
        }
        barColor = if (isDarkTheme) {
            resolveColor(android.R.color.system_accent1_200, Color.parseColor("#97FCD4"))
        } else {
            resolveColor(android.R.color.system_accent1_700, Color.parseColor("#00513B"))
        }
        textColor = if (isDarkTheme) {
            Color.parseColor("#F2F5F3")
        } else {
            Color.parseColor("#161D1A")
        }

        bgPaint.color = surfaceColor
        bgPaint.alpha = 242
        bgPaint.setShadowLayer(dp(6f), dp(2f), dp(2f), Color.argb(90, 0, 0, 0))

        borderPaint.color = borderColor
        borderPaint.alpha = 115
        borderPaint.strokeWidth = dp(1.25f)

        dotPaint.color = recRedColor
        dotHaloPaint.color = recRedColor
        barPaint.color = barColor

        textPaint.color = textColor
        textPaint.textSize = dp(13.5f)
        textPaint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textPaint.fontFeatureSettings = "tnum"

        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    private fun resolveColor(resId: Int, fallback: Int): Int =
        try {
            context.getColor(resId)
        } catch (_: Exception) {
            fallback
        }

    fun updateLive(elapsedMs: Long, amplitude: Float, preview: Boolean) {
        this.elapsedMs = elapsedMs
        this.targetAmplitude = amplitude.coerceIn(0.08f, 1f)
        this.isPreview = preview
    }

    fun startAnimations() {
        stopAnimations()
        pulseAnimator = ValueAnimator.ofFloat(0f, (2.0 * PI).toFloat()).apply {
            duration = 1200L
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { anim ->
                phase = anim.animatedValue as Float
                val desired = if (isPreview) {
                    (0.45f + 0.35f * sin(phase * 1.5f)).coerceIn(0.15f, 0.95f)
                } else {
                    targetAmplitude
                }
                smoothedAmplitude += (desired - smoothedAmplitude) * 0.25f
                invalidate()
            }
            start()
        }
    }

    fun stopAnimations() {
        pulseAnimator?.cancel()
        pulseAnimator = null
    }

    fun animateEnter() {
        alpha = 0f
        when (dockEdge) {
            DockEdge.LEFT -> translationX = -pillWidthPx * 0.85f
            DockEdge.RIGHT -> translationX = pillWidthPx * 0.85f
            DockEdge.TOP -> translationY = -pillHeightPx * 0.85f
            DockEdge.BOTTOM -> translationY = pillHeightPx * 0.85f
        }
        animate()
            .translationX(0f)
            .translationY(0f)
            .alpha(1f)
            .setDuration(240L)
            .setInterpolator(OvershootInterpolator(1.05f))
            .setListener(null)
            .start()
    }

    fun animateExit(onEnd: () -> Unit) {
        val targetX = when (dockEdge) {
            DockEdge.LEFT -> -pillWidthPx * 0.9f
            DockEdge.RIGHT -> pillWidthPx * 0.9f
            else -> 0f
        }
        val targetY = when (dockEdge) {
            DockEdge.TOP -> -pillHeightPx * 0.9f
            DockEdge.BOTTOM -> pillHeightPx * 0.9f
            else -> 0f
        }
        animate()
            .translationX(targetX)
            .translationY(targetY)
            .alpha(0f)
            .setDuration(170L)
            .setInterpolator(AccelerateInterpolator())
            .setListener(
                object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        stopAnimations()
                        onEnd()
                    }

                    override fun onAnimationCancel(animation: Animator) {
                        stopAnimations()
                        onEnd()
                    }
                },
            )
            .start()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(pillWidthPx, pillHeightPx)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val pad = dp(4f)
        val left = if (dockEdge == DockEdge.LEFT) 0f else pad
        val top = if (dockEdge == DockEdge.TOP) 0f else pad
        val right = if (dockEdge == DockEdge.RIGHT) width.toFloat() else width - pad
        val bottom = if (dockEdge == DockEdge.BOTTOM) height.toFloat() else height - pad

        bgRect.set(left, top, right, bottom)
        val outerR = (bottom - top) / 2f
        val edgeR = dp(4f)

        val radii = when (dockEdge) {
            DockEdge.LEFT -> floatArrayOf(edgeR, edgeR, outerR, outerR, outerR, outerR, edgeR, edgeR)
            DockEdge.RIGHT -> floatArrayOf(outerR, outerR, edgeR, edgeR, edgeR, edgeR, outerR, outerR)
            DockEdge.TOP -> floatArrayOf(edgeR, edgeR, edgeR, edgeR, outerR, outerR, outerR, outerR)
            DockEdge.BOTTOM -> floatArrayOf(outerR, outerR, outerR, outerR, edgeR, edgeR, edgeR, edgeR)
        }

        bgPath.reset()
        bgPath.addRoundRect(bgRect, radii, Path.Direction.CW)
        canvas.drawPath(bgPath, bgPaint)
        canvas.drawPath(bgPath, borderPaint)

        val cy = bgRect.centerY()

        // 1. Breathing recording dot with amplitude halo
        val dotCx = bgRect.left + dp(18f)
        val breath = (sin(phase) + 1f) * 0.5f
        val haloRadius = dp(6.5f) + dp(4.5f) * (breath * 0.45f + smoothedAmplitude * 0.55f)
        dotHaloPaint.alpha = (45 + (70 * breath)).roundToInt().coerceIn(30, 120)
        canvas.drawCircle(dotCx, cy, haloRadius, dotHaloPaint)
        canvas.drawCircle(dotCx, cy, dp(4.6f), dotPaint)

        // 2. 5 live animated waveform bars
        val barCount = 5
        val barWidth = dp(3f)
        val barGap = dp(3.5f)
        val barsStartX = dotCx + dp(14f)
        val maxBarHeight = (bgRect.height() - dp(16f)).coerceAtLeast(dp(12f))
        val minBarHeight = dp(5f)
        val corner = barWidth / 2f

        for (i in 0 until barCount) {
            val wave = (sin(phase * 2f + i * 1.15f) + 1f) * 0.5f
            val weight = when (i) {
                0, 4 -> 0.58f
                1, 3 -> 0.84f
                else -> 1.0f
            }
            val level = (0.18f + smoothedAmplitude * 0.82f) * (0.45f + 0.55f * wave) * weight
            val h = (minBarHeight + (maxBarHeight - minBarHeight) * level).coerceIn(minBarHeight, maxBarHeight)
            val x = barsStartX + i * (barWidth + barGap)
            barRect.set(x, cy - h / 2f, x + barWidth, cy + h / 2f)
            canvas.drawRoundRect(barRect, corner, corner, barPaint)
        }

        // 3. Elapsed timer (or "SNAP" in alignment preview)
        val label = if (isPreview) {
            "SNAP"
        } else {
            val totalSec = (elapsedMs / 1000L).coerceAtLeast(0L)
            val mins = totalSec / 60L
            val secs = totalSec % 60L
            "%d:%02d".format(mins, secs)
        }
        val textX = barsStartX + barCount * (barWidth + barGap) + dp(6f)
        val fm = textPaint.fontMetrics
        val textY = cy - (fm.ascent + fm.descent) / 2f
        canvas.drawText(label, textX, textY, textPaint)
    }
}
