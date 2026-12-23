package tv.pult.remote.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import tv.pult.remote.R
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Аналоговый стик виртуального геймпада.
 *
 * Отдаёт нормализованные координаты -1..1 (x вправо, y вниз) и короткий
 * клик по стику (L3/R3). События движения троттлятся, чтобы не забивать
 * Bluetooth-канал лишними отчётами.
 */
class GamepadStickView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var onStick: ((x: Float, y: Float) -> Unit)? = null
    var onStickClick: (() -> Unit)? = null

    /** Порог, ниже которого стик считается в центре (доля радиуса). */
    var deadZone = 0.14f

    private val density = resources.displayMetrics.density
    private val touchSlop = 8f * density

    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.card)
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = ContextCompat.getColor(context, R.color.stroke)
    }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = ContextCompat.getColor(context, R.color.stroke)
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.card_2)
    }
    private val thumbRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = ContextCompat.getColor(context, R.color.stroke)
    }
    private val accent = ContextCompat.getColor(context, R.color.accent)

    private var nx = 0f
    private var ny = 0f
    private var active = false
    private var moved = false
    private var downAt = 0L
    private var downX = 0f
    private var downY = 0f
    private var lastDispatch = 0L

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                active = true
                moved = false
                downAt = SystemClock.uptimeMillis()
                downX = event.x
                downY = event.y
                parent?.requestDisallowInterceptTouchEvent(true)
                updateStick(event.x, event.y, force = true)
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                updateStick(event.x, event.y, force = false)
                return true
            }

            MotionEvent.ACTION_UP -> {
                val quickTap = !moved && SystemClock.uptimeMillis() - downAt < 350
                active = false
                reset(force = true)
                if (quickTap) {
                    performClick()
                    onStickClick?.invoke()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                active = false
                reset(force = true)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun updateStick(x: Float, y: Float, force: Boolean) {
        val radius = stickRadius()
        if (radius <= 0f) return
        if (hypot(x - downX, y - downY) > touchSlop) moved = true

        var dx = (x - width / 2f) / radius
        var dy = (y - height / 2f) / radius
        val length = hypot(dx, dy)
        if (length > 1f) {
            dx /= length
            dy /= length
        }
        nx = if (abs(dx) < deadZone) 0f else dx
        ny = if (abs(dy) < deadZone) 0f else dy
        invalidate()

        val now = SystemClock.uptimeMillis()
        if (force || now - lastDispatch >= 16) {
            lastDispatch = now
            onStick?.invoke(nx, ny)
        }
    }

    private fun reset(force: Boolean) {
        nx = 0f
        ny = 0f
        invalidate()
        val now = SystemClock.uptimeMillis()
        if (force || now - lastDispatch >= 16) {
            lastDispatch = now
            onStick?.invoke(0f, 0f)
        }
    }

    private fun stickRadius(): Float = min(width, height) / 2f - 2f * density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val radius = stickRadius()
        if (radius <= 0f) return

        canvas.drawCircle(cx, cy, radius, basePaint)
        canvas.drawCircle(cx, cy, radius, ringPaint)

        // Перекрестие в центре — чтобы стик читался как аналоговый.
        val cross = radius * 0.28f
        canvas.drawLine(cx - cross, cy, cx + cross, cy, crossPaint)
        canvas.drawLine(cx, cy - cross, cx, cy + cross, crossPaint)

        val thumbRadius = radius * 0.36f
        val travel = radius - thumbRadius - 2f * density
        val tx = cx + nx * travel
        val ty = cy + ny * travel

        thumbPaint.color = if (active) accent else ContextCompat.getColor(context, R.color.card_2)
        thumbPaint.alpha = if (active) 90 else 255
        canvas.drawCircle(tx, ty, thumbRadius, thumbPaint)

        thumbRingPaint.color = if (active) accent else ContextCompat.getColor(context, R.color.stroke)
        canvas.drawCircle(tx, ty, thumbRadius, thumbRingPaint)

        thumbPaint.color = ContextCompat.getColor(context, R.color.text_primary)
        thumbPaint.alpha = if (active) 230 else 160
        canvas.drawCircle(tx, ty, 3f * density, thumbPaint)
    }
}
