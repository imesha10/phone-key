package com.phonekey.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.core.graphics.ColorUtils
import kotlin.math.abs

/**
 * Full-screen atmospheric studio backdrop.
 *
 * It is a still picture and costs nothing while it stands still. Only the short fade between normal
 * and live typing is animated, and drawing stops as soon as that is done.
 */
class StudioBackdropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var palette: ThemePalette = ThemePalettes.AURORA
    private var liveTarget = 0f
    private var liveBlend = 0f
    private var lastFrameMs = 0L

    private val bgPaint = Paint()
    private val orbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var cachedBgW = 0
    private var cachedBgH = 0
    private var cachedPaletteId = ""

    private val nextFrame = Runnable { invalidate() }

    fun setThemePalette(newPalette: ThemePalette) {
        palette = newPalette
        cachedPaletteId = ""
        invalidate()
    }

    fun setLiveActive(active: Boolean) {
        val target = if (active) 1f else 0f
        if (target == liveTarget) return
        liveTarget = target
        lastFrameMs = SystemClock.uptimeMillis()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(nextFrame)
        super.onDetachedFromWindow()
    }

    private fun advanceFade() {
        if (liveBlend == liveTarget) return
        val now = SystemClock.uptimeMillis()
        val dt = (now - lastFrameMs).coerceIn(1L, 160L) / 1000f
        lastFrameMs = now
        liveBlend += (liveTarget - liveBlend) * (dt * 4.5f).coerceIn(0f, 1f)
        if (abs(liveTarget - liveBlend) < 0.01f) liveBlend = liveTarget
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        advanceFade()

        if (cachedBgW != width || cachedBgH != height || cachedPaletteId != palette.id) {
            cachedBgW = width
            cachedBgH = height
            cachedPaletteId = palette.id
            bgPaint.shader = LinearGradient(
                0f,
                0f,
                w * 0.25f,
                h,
                intArrayOf(palette.bgTop, palette.bgMid, palette.bgBottom),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val alphaScale = if (palette.isLight) 0.16f else 0.28f

        val color1 = ColorUtils.blendARGB(palette.nebulaPrimary, palette.neovimAccent, liveBlend * 0.45f)
        val cx1 = w * 0.25f
        val cy1 = h * 0.29f
        val r1 = (w * 0.72f).coerceAtLeast(1f)
        val a1 = ((alphaScale + liveBlend * 0.08f) * 255f).toInt().coerceIn(0, 130)
        orbPaint.shader = RadialGradient(
            cx1,
            cy1,
            r1,
            intArrayOf(
                ColorUtils.setAlphaComponent(color1, a1),
                ColorUtils.setAlphaComponent(color1, a1 / 3),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx1, cy1, r1, orbPaint)

        val color2 = ColorUtils.blendARGB(palette.nebulaSecondary, palette.accentPrimary, liveBlend * 0.4f)
        val cx2 = w * 0.88f
        val cy2 = h * 0.78f
        val r2 = (w * 0.78f).coerceAtLeast(1f)
        val a2 = ((alphaScale * 0.85f + liveBlend * 0.08f) * 255f).toInt().coerceIn(0, 125)
        orbPaint.shader = RadialGradient(
            cx2,
            cy2,
            r2,
            intArrayOf(
                ColorUtils.setAlphaComponent(color2, a2),
                ColorUtils.setAlphaComponent(color2, a2 / 3),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx2, cy2, r2, orbPaint)

        if (liveBlend != liveTarget) {
            // Never more than one pending frame, however often something else causes a redraw.
            removeCallbacks(nextFrame)
            postDelayed(nextFrame, FADE_FRAME_MS)
        }
    }

    private companion object {
        const val FADE_FRAME_MS = 33L
    }
}
