package com.phonekey.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.graphics.ColorUtils
import com.phonekey.app.prefs.HapticStrength
import kotlin.math.abs

/**
 * Ergonomic horizontal thumb cursor scrubber for precision character-by-character
 * navigation in Chat mode. Dragging left/right emits stepped cursor moves with
 * per-step tactile ticks, and holding near either edge gently glides continuously.
 */
class CursorScrubberView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var onCursorStep: ((direction: Int) -> Unit)? = null
    var hapticStrength: HapticStrength = HapticStrength.CRISP

    private var palette: ThemePalette = ThemePalettes.AURORA
    private val density = resources.displayMetrics.density

    private val trackRect = RectF()
    private val thumbRect = RectF()

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1.2f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 11.5f * density
        isFakeBoldText = true
    }

    private var isDragging = false
    private var lastX = 0f
    private var accumulatedDx = 0f
    private var thumbNormalizedX = 0.5f // 0..1 visual puck position
    private var edgeDirection = 0

    private val edgeRepeatRunnable = object : Runnable {
        override fun run() {
            if (isDragging && edgeDirection != 0) {
                emitStep(edgeDirection)
                postDelayed(this, EDGE_REPEAT_MS)
            }
        }
    }

    fun setThemePalette(newPalette: ThemePalette) {
        palette = newPalette
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredHeight = (36f * density).toInt()
        val resolvedHeight = resolveSize(desiredHeight, heightMeasureSpec)
        setMeasuredDimension(getDefaultSize(suggestedMinimumWidth, widthMeasureSpec), resolvedHeight)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val pad = 1f * density
        val radius = h * 0.5f
        trackRect.set(pad, pad, w - pad, h - pad)

        trackPaint.color = if (isDragging) {
            ColorUtils.blendARGB(palette.glassSurface, palette.accentPrimary, 0.14f)
        } else {
            palette.glassSurface
        }
        canvas.drawRoundRect(trackRect, radius, radius, trackPaint)

        borderPaint.color = if (isDragging) palette.accentPrimary else palette.glassBorder
        canvas.drawRoundRect(trackRect, radius, radius, borderPaint)

        // Subtle tactile tick marks along the scrubber track
        tickPaint.color = ColorUtils.setAlphaComponent(palette.textSecondary, if (isDragging) 120 else 65)
        val tickCount = 21
        val marginX = 22f * density
        val span = (w - marginX * 2f).coerceAtLeast(1f)
        for (i in 0 until tickCount) {
            val frac = i.toFloat() / (tickCount - 1).toFloat()
            val tx = marginX + span * frac
            val tickHalfH = if (i % 5 == 0) 6f * density else 3.5f * density
            canvas.drawLine(tx, h * 0.5f - tickHalfH, tx, h * 0.5f + tickHalfH, tickPaint)
        }

        // Thumb indicator pill
        val thumbW = if (isDragging) 58f * density else 148f * density
        val thumbH = h - 8f * density
        val minCenter = thumbW * 0.5f + 4f * density
        val maxCenter = (w - thumbW * 0.5f - 4f * density).coerceAtLeast(minCenter)
        val centerX = (minCenter + (maxCenter - minCenter) * thumbNormalizedX).coerceIn(minCenter, maxCenter)

        thumbRect.set(
            centerX - thumbW * 0.5f,
            (h - thumbH) * 0.5f,
            centerX + thumbW * 0.5f,
            (h + thumbH) * 0.5f
        )

        thumbPaint.color = if (isDragging) {
            palette.accentPrimary
        } else {
            ColorUtils.setAlphaComponent(palette.accentPrimary, if (palette.isLight) 42 else 52)
        }
        canvas.drawRoundRect(thumbRect, thumbH * 0.5f, thumbH * 0.5f, thumbPaint)

        labelPaint.color = if (isDragging) palette.accentOnColor else palette.textPrimary
        val textY = h * 0.5f - (labelPaint.descent() + labelPaint.ascent()) * 0.5f
        val text = if (isDragging) "◀  ▶" else "‹  Slide Cursor  ›"
        canvas.drawText(text, centerX, textY, labelPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val stepPx = STEP_DP * density
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                isDragging = true
                lastX = event.x
                accumulatedDx = 0f
                thumbNormalizedX = (event.x / width.coerceAtLeast(1)).coerceIn(0f, 1f)
                updateEdgeGlide(event.x)
                HapticHelper.performScrubTick(this, hapticStrength)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!isDragging) return false
                val dx = event.x - lastX
                lastX = event.x
                accumulatedDx += dx

                while (abs(accumulatedDx) >= stepPx) {
                    val dir = if (accumulatedDx > 0f) 1 else -1
                    accumulatedDx -= dir * stepPx
                    emitStep(dir)
                }

                thumbNormalizedX = (event.x / width.coerceAtLeast(1)).coerceIn(0f, 1f)
                updateEdgeGlide(event.x)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                stopDragging()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        stopDragging()
        super.onDetachedFromWindow()
    }

    private fun updateEdgeGlide(x: Float) {
        val w = width.toFloat().coerceAtLeast(1f)
        val frac = x / w
        val nextDir = when {
            frac < 0.11f -> -1
            frac > 0.89f -> 1
            else -> 0
        }
        if (nextDir != edgeDirection) {
            edgeDirection = nextDir
            removeCallbacks(edgeRepeatRunnable)
            if (edgeDirection != 0) {
                postDelayed(edgeRepeatRunnable, EDGE_INITIAL_DELAY_MS)
            }
        }
    }

    private fun emitStep(direction: Int) {
        HapticHelper.performScrubTick(this, hapticStrength)
        onCursorStep?.invoke(direction)
    }

    private fun stopDragging() {
        isDragging = false
        edgeDirection = 0
        accumulatedDx = 0f
        thumbNormalizedX = 0.5f
        removeCallbacks(edgeRepeatRunnable)
        parent?.requestDisallowInterceptTouchEvent(false)
        invalidate()
    }

    companion object {
        private const val STEP_DP = 14f
        private const val EDGE_INITIAL_DELAY_MS = 220L
        private const val EDGE_REPEAT_MS = 75L
    }
}
