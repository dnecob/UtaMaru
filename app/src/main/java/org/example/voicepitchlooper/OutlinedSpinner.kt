package org.example.voicepitchlooper

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.PopupWindow
import android.widget.Spinner
import android.widget.TextView

// Keep Spinner's adapter, selectedItemPosition and selection callbacks; replace only its popup.
// MODE_DIALOG avoids the native dropdown's drag-to-open forwarding listener.
internal class OutlinedSpinner(context: Context) : Spinner(context, Spinner.MODE_DIALOG) {
    private var menu: PopupWindow? = null
    var onExpandedChanged: ((Boolean) -> Unit)? = null

    private fun dp(n: Int): Int = (resources.displayMetrics.density * n + 0.5f).toInt()

    private fun rounded(color: Int, radius: Int, border: Int? = null) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radius).toFloat()
        setColor(color)
        if (border != null) setStroke(dp(1), border)
    }

    override fun performClick(): Boolean {
        if (!isEnabled || !isAttachedToWindow || !isShown || width <= 0) return true
        if (menu?.isShowing == true) {
            menu?.dismiss()
            return true
        }
        val source = adapter ?: return true
        if (source.count == 0) return true
        val palette = UiTheme.palette(context)
        val selected = selectedItemPosition
        val anchor = this
        val rows = object : BaseAdapter() {
            override fun getCount(): Int = source.count
            override fun getItem(position: Int): Any? = source.getItem(position)
            override fun getItemId(position: Int): Long = source.getItemId(position)
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = (convertView as? TextView) ?: TextView(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(48)
                    setPadding(dp(10), dp(8), dp(8), dp(8))
                    textSize = 16f
                    setTextColor(palette.ink)
                    background = RippleDrawable(
                        ColorStateList.valueOf((palette.accent and 0x00ffffff) or 0x33000000),
                        rounded(Color.TRANSPARENT, 5),
                        rounded(Color.WHITE, 5)
                    )
                }
                row.text = getItem(position)?.toString().orEmpty()
                return row
            }
        }
        val inset = dp(5)
        val list = ListView(context).apply {
            adapter = rows
            divider = null
            dividerHeight = 0
            setPadding(inset, inset, inset, inset)
            clipToPadding = true
            // The row itself draws the theme-aware press ripple.
            setSelector(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            isVerticalScrollBarEnabled = true
        }
        // Measure real rows at the popup's width: long translated labels may wrap.
        val rowWidth = (width - 2 * inset).coerceAtLeast(1)
        val widthSpec = View.MeasureSpec.makeMeasureSpec(rowWidth, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        var desiredHeight = 2 * inset
        for (i in 0 until rows.count) {
            val row = rows.getView(i, null, list)
            row.measure(widthSpec, heightSpec)
            desiredHeight += row.measuredHeight
        }
        val frame = Rect()
        getWindowVisibleDisplayFrame(frame)
        val location = IntArray(2)
        getLocationOnScreen(location)
        val placement = dropdownPlacement(location[1], height, frame.top, frame.bottom,
            desiredHeight, dp(4)) ?: return true
        if (placement.height <= 2 * inset) return true

        val popup = PopupWindow(list, width, placement.height, true).apply {
            setBackgroundDrawable(rounded(palette.selector, 7, palette.border))
            elevation = dp(8).toFloat()
            isOutsideTouchable = true
            isClippingEnabled = true
            inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
            setOverlapAnchor(false)
            // Direction is calculated explicitly; avoid the platform's overlapping animation.
            animationStyle = 0
        }
        popup.setOnDismissListener {
            if (menu === popup) {
                menu = null
                onExpandedChanged?.invoke(false)
            }
        }
        list.setOnItemClickListener { _, _, position, _ ->
            popup.dismiss()
            if (anchor.isEnabled && position in 0 until source.count && position != selectedItemPosition) {
                setSelection(position)
            }
        }
        menu = popup
        try {
            // A negative offset places the popup wholly above the anchor when space is limited.
            // Both placements fit the visible frame before PopupWindow lays out its content.
            popup.showAsDropDown(anchor, 0, placement.offset, Gravity.LEFT)
            onExpandedChanged?.invoke(popup.isShowing)
            if (placement.height < desiredHeight && selected in 0 until rows.count) {
                list.setSelection(selected)
            }
        } catch (_: WindowManager.BadTokenException) {
            popup.dismiss()
            menu = null
            onExpandedChanged?.invoke(false)
        }
        return true
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        if (!enabled) menu?.dismiss()
    }

    override fun onDetachedFromWindow() {
        menu?.dismiss()
        super.onDetachedFromWindow()
    }
}

internal data class DropdownPlacement(val height: Int, val offset: Int)

// Offset is relative to the bottom of the anchor, as required by showAsDropDown.
internal fun dropdownPlacement(anchorTop: Int, anchorHeight: Int, frameTop: Int,
                               frameBottom: Int, desiredHeight: Int, gap: Int): DropdownPlacement? {
    val below = (frameBottom - anchorTop - anchorHeight - gap).coerceAtLeast(0)
    val above = (anchorTop - frameTop - gap).coerceAtLeast(0)
    val openAbove = desiredHeight > below && above > below
    val height = minOf(desiredHeight, if (openAbove) above else below)
    if (height <= 0) return null
    return DropdownPlacement(height, if (openAbove) -anchorHeight - height - gap else gap)
}
