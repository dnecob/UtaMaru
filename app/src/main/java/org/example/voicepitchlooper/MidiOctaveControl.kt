package org.example.voicepitchlooper

import android.graphics.Color
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.TextView

internal fun octaveLabel(value: Int) = (if (value > 0) "+" else "") + "$value Oct."

internal fun octaveCaption(caption: String, value: Int): CharSequence {
    if (value == 0) return caption
    val prefix = octaveLabel(value)
    return SpannableString("$prefix  $caption").apply {
        val color = if (value > 0) Color.rgb(224, 53, 53) else Color.rgb(48, 126, 240)
        setSpan(ForegroundColorSpan(color), 0, prefix.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
}

@Suppress("ClickableViewAccessibility")
internal fun TextView.onOctaveHold(open: () -> Unit) {
    val slop = ViewConfiguration.get(context).scaledTouchSlop
    var x = 0f
    var y = 0f
    var pending = false
    val hold = Runnable {
        if (pending && isShown && isAttachedToWindow && hasWindowFocus()) {
            pending = false
            isPressed = false
            open()
        }
    }
    fun cancel() {
        removeCallbacks(hold)
        pending = false
        isPressed = false
    }
    setOnTouchListener { _, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancel()
                x = e.x
                y = e.y
                pending = true
                isPressed = true
                postDelayed(hold, 1000L)
            }
            MotionEvent.ACTION_MOVE -> if (kotlin.math.abs(e.x - x) > slop ||
                kotlin.math.abs(e.y - y) > slop) cancel()
            MotionEvent.ACTION_UP -> {
                val tap = pending
                cancel()
                if (tap) {
                    if (e.eventTime - e.downTime >= 1000L) open() else performClick()
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> cancel()
        }
        true
    }
}
