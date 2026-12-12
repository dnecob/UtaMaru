package org.example.voicepitchlooper

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs

/** Absolute time range on a shared track. Drag snaps to 100 ms; exact note boundaries
 * set by the automatic controls are preserved until the relevant handle is moved. */
internal class MidiTimeRangeSlider(context: Context, private val total: Long) : View(context) {
    init { require(total > 0) }
    private var a = 0L
    private var b = total
    private var playbackPosition: Long? = null
    private val playbackMarker = Path()
    var onRangeChanged: ((Long, Long) -> Unit)? = null
    var onPlaybackSeek: ((Long) -> Unit)? = null
    var previewPlaying = false
    private var seekDragPosition: Long? = null
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    private val palette = UiTheme.palette(context)
    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var pendingThumb = 0 // 1 = A, 2 = B, 3 = ambiguous, 4 = playback seek
    private var dragging = 0
    private var rejectedVertical = false
    private var downX = 0f
    private var downY = 0f
    private var dragOrigin = 0f
    private fun dp(n: Float) = n * density
    private fun leftX() = paddingLeft + dp(24f)
    private fun rightX() = width - paddingRight - dp(24f)
    private fun boundaryX(boundary: Long) = leftX() + ((rightX() - leftX()) *
        (boundary.toDouble() / total)).toFloat()
    private fun aX() = boundaryX(a)
    private fun bX() = boundaryX(b)
    private fun levelY() = dp(19f)

    init { isClickable = true }

    fun setRange(first: Long, last: Long) {
        require(first >= 0 && last > first && last <= total)
        if (a == first && b == last) return
        a = first; b = last
        invalidate()
    }

    fun setPlaybackPosition(position: Long?) {
        val next = position?.coerceIn(0L, total)
        if (playbackPosition == next) return
        playbackPosition = next
        postInvalidateOnAnimation()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec),
            resolveSize(dp(49f).toInt(), heightMeasureSpec))
    }

    private fun line(canvas: Canvas, x0: Float, x1: Float, color: Int) {
        ink.color = color; ink.strokeWidth = dp(6f); ink.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(x0, levelY(), x1, levelY(), ink)
    }

    private fun text(canvas: Canvas, value: String, x: Float, y: Float, size: Float, color: Int, align: Paint.Align = Paint.Align.CENTER) {
        ink.color = color; ink.textSize = dp(size); ink.textAlign = align
        ink.style = Paint.Style.FILL
        canvas.drawText(value, x, y, ink)
    }

    private fun thumb(canvas: Canvas, x: Float, name: String, color: Int) {
        ink.color = palette.handleOutline
        canvas.drawCircle(x, levelY(), dp(13f), ink)
        ink.color = color
        canvas.drawCircle(x, levelY(), dp(11f), ink)
        text(canvas, name, x, levelY() + dp(4f), 11f, palette.surface)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (rightX() <= leftX()) return
        line(canvas, leftX(), rightX(), palette.track)
        line(canvas, aX(), bX(), palette.accent)
        text(canvas, "0:00.0", leftX() - dp(16f), levelY() + dp(25f), 11f, palette.muted, Paint.Align.LEFT)
        text(canvas, MidiTimeRange.format(total), rightX() + dp(16f), levelY() + dp(25f), 11f, palette.muted, Paint.Align.RIGHT)
        // Keep the active handle above the other when both are close together.
        if (dragging == 1) {
            thumb(canvas, bX(), "B", palette.high)
            thumb(canvas, aX(), "A", palette.low)
        } else {
            thumb(canvas, aX(), "A", palette.low)
            thumb(canvas, bX(), "B", palette.high)
        }
        // During a seek gesture show the requested position, not the old playback clock.
        (seekDragPosition ?: playbackPosition)?.let { position ->
            val x = boundaryX(position)
            ink.style = Paint.Style.FILL
            ink.color = palette.ink
            playbackMarker.reset()
            playbackMarker.moveTo(x - dp(4f), dp(0f))
            playbackMarker.lineTo(x + dp(4f), dp(0f))
            playbackMarker.lineTo(x, dp(5f))
            playbackMarker.close()
            canvas.drawPath(playbackMarker, ink)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || total <= MidiTimeRange.minGap(total) || rightX() <= leftX()) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (abs(event.y - levelY()) > dp(24f)) return false
                if (previewPlaying) {
                    pendingThumb = 4
                    seekDragPosition = playbackTarget(event.x)
                    invalidate()
                } else {
                    val da = abs(event.x - aX()); val db = abs(event.x - bX())
                    if (minOf(da, db) > dp(24f)) return false
                    pendingThumb = if (abs(da - db) < dp(1f)) 3 else if (da < db) 1 else 2
                }
                dragging = 0; rejectedVertical = false
                downX = event.x; downY = event.y
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (pendingThumb == 0) return false
                if (dragging == 0) {
                    val dx = event.x - downX; val dy = event.y - downY
                    if (rejectedVertical) return true
                    if (abs(dy) > touchSlop && abs(dy) > abs(dx)) {
                        rejectedVertical = true; return true
                    }
                    if (abs(dx) <= touchSlop || abs(dx) <= abs(dy) * 1.2f) return true
                    dragging = if (pendingThumb == 3) { if (dx < 0) 1 else 2 } else pendingThumb
                    dragOrigin = if (dragging == 1) aX() else bX()
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (dragging == 4) {
                    seekDragPosition = playbackTarget(event.x)
                    invalidate()
                } else updateAt(dragOrigin + event.x - downX)
                return true
            }
            MotionEvent.ACTION_UP -> {
                val seek = if (pendingThumb == 4 && !rejectedVertical && previewPlaying)
                    playbackTarget(event.x) else null
                if (dragging in 1..2) updateAt(dragOrigin + event.x - downX)
                val handled = pendingThumb != 0
                resetGesture()
                if (seek != null) onPlaybackSeek?.invoke(seek)
                if (handled) performClick()
                return handled
            }
            MotionEvent.ACTION_CANCEL -> {
                val handled = pendingThumb != 0
                resetGesture(); return handled
            }
        }
        return super.onTouchEvent(event)
    }

    private fun resetGesture() {
        parent?.requestDisallowInterceptTouchEvent(false)
        pendingThumb = 0; dragging = 0; rejectedVertical = false
        seekDragPosition = null
        invalidate()
    }

    private fun playbackTarget(x: Float): Long {
        val fraction = ((x - leftX()).toDouble() / (rightX() - leftX())).coerceIn(0.0, 1.0)
        return MidiTimeRange.snap(fraction, total).coerceIn(a, b - minOf(24L, b - a))
    }

    private fun updateAt(x: Float) {
        val fraction = ((x - leftX()).toDouble() / (rightX() - leftX())).coerceIn(0.0, 1.0)
        val boundary = MidiTimeRange.snap(fraction, total)
        val gap = minOf(MidiTimeRange.minGap(total), b - a)
        val first = if (dragging == 1) boundary.coerceIn(0L, b - gap) else a
        val last = if (dragging == 2) boundary.coerceIn(a + gap, total) else b
        if (first != a || last != b) {
            setRange(first, last)
            onRangeChanged?.invoke(first, last)
        }
    }

    override fun performClick(): Boolean { super.performClick(); return true }
}
