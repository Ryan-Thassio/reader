package com.example.lupareader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs

/**
 * Mostra uma página (bitmap) e um ponteiro de mouse controlado como touchpad.
 * A lupa acompanha o ponteiro.
 */
class ReaderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class LensStyle { FLOATING, DOCKED }

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    var onPageSwipe: ((Int) -> Unit)? = null
    var onLensToggled: ((Boolean) -> Unit)? = null

    var pointerMode = true
        set(v) { field = v; invalidate() }
    var lensEnabled = true
        set(v) { field = v; invalidate() }
    var lensZoom = 2.5f
        set(v) { field = v; invalidate() }
    var lensStyle = LensStyle.FLOATING
        set(v) { field = v; invalidate() }
    var lensRadiusDp = 90f
        set(v) { field = v; invalidate() }
    var sensitivity = 1.5f
    var themeMode = 0
        set(v) { field = v; applyTheme(); invalidate() }

    private var bitmap: Bitmap? = null
    private var pageScale = 1f
    private var offsetX = 0f
    private var offsetY = 0f
    private var pointerX = 0f
    private var pointerY = 0f
    private var pointerInit = false

    private var lastX = 0f
    private var lastY = 0f
    private var lastCx = 0f
    private var lastCy = 0f
    private var multi = false

    private var bgColor = 0xFF424242.toInt()
    private var lensBg = Color.WHITE

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(3f)
        color = 0xFF1E88E5.toInt()
    }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        color = 0xFFE53935.toInt()
    }
    private val arrowFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val arrowStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        color = Color.BLACK
    }
    private val arrow = Path().apply {
        moveTo(0f, 0f)
        lineTo(0f, dp(18f))
        lineTo(dp(4.5f), dp(14f))
        lineTo(dp(8f), dp(21f))
        lineTo(dp(11f), dp(19.5f))
        lineTo(dp(7.5f), dp(13f))
        lineTo(dp(13f), dp(13f))
        close()
    }
    private val clipPath = Path()
    private val rect = RectF()

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val ns = (pageScale * d.scaleFactor).coerceIn(1f, 4f)
                val ratio = ns / pageScale
                offsetX = d.focusX - (d.focusX - offsetX) * ratio
                offsetY = d.focusY - (d.focusY - offsetY) * ratio
                pageScale = ns
                clampOffsets()
                invalidate()
                return true
            }
        })

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true

            override fun onDoubleTap(e: MotionEvent): Boolean {
                lensEnabled = !lensEnabled
                onLensToggled?.invoke(lensEnabled)
                return true
            }

            override fun onFling(
                e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float
            ): Boolean {
                if (!pointerMode && !multi && pageScale < 1.05f &&
                    abs(vx) > 1200f && abs(vx) > abs(vy) * 1.5f
                ) {
                    onPageSwipe?.invoke(if (vx < 0) 1 else -1)
                    return true
                }
                return false
            }
        })

    init {
        applyTheme()
    }

    private fun applyTheme() {
        when (themeMode) {
            1 -> {
                paint.colorFilter = ColorMatrixColorFilter(
                    ColorMatrix(
                        floatArrayOf(
                            -1f, 0f, 0f, 0f, 255f,
                            0f, -1f, 0f, 0f, 255f,
                            0f, 0f, -1f, 0f, 255f,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                )
                bgColor = Color.BLACK
                lensBg = Color.BLACK
            }
            2 -> {
                paint.colorFilter = ColorMatrixColorFilter(
                    ColorMatrix(
                        floatArrayOf(
                            0.96f, 0f, 0f, 0f, 0f,
                            0f, 0.90f, 0f, 0f, 0f,
                            0f, 0f, 0.74f, 0f, 0f,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                )
                bgColor = 0xFF5B4636.toInt()
                lensBg = 0xFFF4E5BD.toInt()
            }
            else -> {
                paint.colorFilter = null
                bgColor = 0xFF424242.toInt()
                lensBg = Color.WHITE
            }
        }
    }

    fun setBitmap(bmp: Bitmap?) {
        val old = bitmap
        bitmap = bmp
        bmp?.setHasMipMap(true)
        offsetY = 0f
        clampOffsets()
        invalidate()
        if (old != null && old !== bmp) old.recycle()
    }

    fun resetView() {
        pageScale = 1f
        offsetY = 0f
        clampOffsets()
        invalidate()
    }

    private fun scale(): Float {
        val bmp = bitmap ?: return 1f
        if (width == 0) return 1f
        return width.toFloat() / bmp.width * pageScale
    }

    private fun clampOffsets() {
        val bmp = bitmap ?: return
        val s = scale()
        val cw = bmp.width * s
        val ch = bmp.height * s
        offsetX = if (cw <= width) (width - cw) / 2f else offsetX.coerceIn(width - cw, 0f)
        offsetY = if (ch <= height) (height - ch) / 2f else offsetY.coerceIn(height - ch, 0f)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (!pointerInit && w > 0 && h > 0) {
            pointerX = w / 2f
            pointerY = h / 2f
            pointerInit = true
        } else {
            pointerX = pointerX.coerceIn(0f, w.toFloat())
            pointerY = pointerY.coerceIn(0f, h.toFloat())
        }
        clampOffsets()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(bgColor)
        val bmp = bitmap ?: return
        val s = scale()

        canvas.save()
        canvas.translate(offsetX, offsetY)
        canvas.scale(s, s)
        canvas.drawBitmap(bmp, 0f, 0f, paint)
        canvas.restore()

        if (!pointerMode) return
        val floating = lensEnabled && lensStyle == LensStyle.FLOATING
        if (lensEnabled) drawLens(canvas, bmp, s)
        if (!floating) {
            canvas.save()
            canvas.translate(pointerX, pointerY)
            canvas.drawPath(arrow, arrowFill)
            canvas.drawPath(arrow, arrowStroke)
            canvas.restore()
        }
    }

    private fun drawLens(canvas: Canvas, bmp: Bitmap, s: Float) {
        val bx = (pointerX - offsetX) / s
        val by = (pointerY - offsetY) / s
        val z = s * lensZoom
        val cx: Float
        val cy: Float
        clipPath.reset()

        if (lensStyle == LensStyle.FLOATING) {
            val r = dp(lensRadiusDp)
            cx = pointerX
            cy = pointerY
            clipPath.addCircle(cx, cy, r, Path.Direction.CW)
        } else {
            val margin = dp(8f)
            val h = height * 0.22f
            val top = if (pointerY > height / 2f) margin else height - h - margin
            rect.set(margin, top, width - margin, top + h)
            cx = rect.centerX()
            cy = rect.centerY()
            clipPath.addRoundRect(rect, dp(12f), dp(12f), Path.Direction.CW)
        }

        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawColor(lensBg)
        canvas.translate(cx, cy)
        canvas.scale(z, z)
        canvas.translate(-bx, -by)
        canvas.drawBitmap(bmp, 0f, 0f, paint)
        canvas.restore()

        canvas.drawPath(clipPath, borderPaint)
        val c = dp(8f)
        canvas.drawLine(cx - c, cy, cx + c, cy, crossPaint)
        canvas.drawLine(cx, cy - c, cx, cy + c, crossPaint)
    }

    private fun movePointer(dx: Float, dy: Float) {
        var nx = pointerX + dx * sensitivity
        var ny = pointerY + dy * sensitivity
        val w = width.toFloat()
        val h = height.toFloat()
        // Empurrar o ponteiro contra a borda rola a página (como num touchpad).
        if (nx < 0f) { offsetX -= nx; nx = 0f } else if (nx > w) { offsetX -= nx - w; nx = w }
        if (ny < 0f) { offsetY -= ny; ny = 0f } else if (ny > h) { offsetY -= ny - h; ny = h }
        pointerX = nx
        pointerY = ny
        clampOffsets()
        invalidate()
    }

    private fun setCentroid(e: MotionEvent, skip: Int) {
        var sx = 0f
        var sy = 0f
        var n = 0
        for (i in 0 until e.pointerCount) {
            if (i == skip) continue
            sx += e.getX(i)
            sy += e.getY(i)
            n++
        }
        if (n > 0) { lastCx = sx / n; lastCy = sy / n }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (bitmap == null) return false
        scaleDetector.onTouchEvent(e)
        gestureDetector.onTouchEvent(e)

        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = e.x
                lastY = e.y
                multi = false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                multi = true
                setCentroid(e, -1)
            }
            MotionEvent.ACTION_POINTER_UP -> setCentroid(e, e.actionIndex)
            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount >= 2) {
                    // Dois dedos: rolar a página (o pinch cuida do zoom).
                    val ox = lastCx
                    val oy = lastCy
                    setCentroid(e, -1)
                    offsetX += lastCx - ox
                    offsetY += lastCy - oy
                    clampOffsets()
                    invalidate()
                } else if (!multi) {
                    val dx = e.x - lastX
                    val dy = e.y - lastY
                    lastX = e.x
                    lastY = e.y
                    if (pointerMode) {
                        movePointer(dx, dy)
                    } else {
                        offsetX += dx
                        offsetY += dy
                        clampOffsets()
                        invalidate()
                    }
                }
            }
        }
        return true
    }
}
