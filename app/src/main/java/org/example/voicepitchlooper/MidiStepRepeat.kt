package org.example.voicepitchlooper

import android.view.MotionEvent
import android.view.View

internal fun installMidiStepRepeat(button: View, action: () -> Unit) {
    with(button) {
            setOnClickListener { action() }
            // A short tap performs one step on release. After one second held,
            // repeat every 100 ms until release/cancel/detach or a range limit.
            var held = false
            var repeated = false
            val repeat = object : Runnable {
                override fun run() {
                    if (!held || !isEnabled || !isAttachedToWindow) return
                    repeated = true
                    action()
                    if (held && isEnabled) postDelayed(this, MidiTimeRange.REPEAT_MS)
                }
            }
            fun cancelHold() {
                held = false; isPressed = false; removeCallbacks(repeat)
            }
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (!v.isEnabled) false else {
                            cancelHold(); held = true; repeated = false; isPressed = true
                            postDelayed(repeat, MidiTimeRange.HOLD_MS); true
                        }
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (event.x < 0 || event.x >= width || event.y < 0 || event.y >= height) cancelHold()
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        val click = held && !repeated && v.isEnabled
                        cancelHold()
                        if (click) v.performClick()
                        true
                    }
                    MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> { cancelHold(); true }
                    else -> true
                }
            }
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) { cancelHold() }
            })
    }
}
