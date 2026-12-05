package org.example.voicepitchlooper

import android.app.Activity
import android.app.AlertDialog
import android.os.CancellationSignal
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.util.concurrent.Executors

/** A fresh, read-only library search each time the MIDI chooser is opened. */
internal class MidiLibraryDialog(
    private val activity: Activity,
    private val hasPermission: Boolean,
    private val onPermission: () -> Unit,
    private val onBrowse: () -> Unit,
    private val onScanned: (List<MidiLibrary.Entry>) -> Unit,
    private val onSelect: (MidiLibrary.Entry) -> Unit
) {
    private val colors = UiTheme.palette(activity)
    private val executor = Executors.newSingleThreadExecutor()
    private var signal: CancellationSignal? = null
    private var closed = false
    private var entries = emptyList<MidiLibrary.Entry>()
    private var scanning = false
    private var failed = false
    private lateinit var dialog: AlertDialog
    private lateinit var search: EditText
    private lateinit var refresh: Button
    private lateinit var status: TextView
    private lateinit var list: ListView
    private val adapter = EntryAdapter()

    private fun dp(value: Int) = (activity.resources.displayMetrics.density * value + 0.5f).toInt()

    fun show() {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(0))
            isFocusableInTouchMode = true
        }
        content.addView(TextView(activity).apply {
            textSize = 13f
            setTextColor(colors.muted)
            setText(R.string.midi_library_subtitle)
            setPadding(dp(2), dp(2), dp(2), dp(2))
        })
        content.addView(TextView(activity).apply {
            textSize = 12f
            setTextColor(colors.muted)
            setText(R.string.midi_library_settings_notice)
            setPadding(dp(2), dp(0), dp(2), dp(6))
        })
        val tools = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        search = EditText(activity).apply {
            setSingleLine(true)
            hint = activity.getString(R.string.midi_library_search)
            textSize = 15f
        }
        refresh = Button(activity).apply {
            setText(R.string.midi_library_refresh)
            setOnClickListener { refresh() }
        }
        tools.addView(search, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        tools.addView(refresh, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(tools)
        status = TextView(activity).apply {
            textSize = 13f
            setTextColor(colors.muted)
            setPadding(dp(2), dp(8), dp(2), dp(8))
        }
        content.addView(status)
        list = ListView(activity).apply {
            adapter = this@MidiLibraryDialog.adapter
            setOnItemClickListener { _, _, position, _ ->
                val entry = this@MidiLibraryDialog.adapter.getItem(position)
                dismiss()
                onSelect(entry)
            }
        }
        val height = minOf(dp(360), activity.resources.displayMetrics.heightPixels * 45 / 100)
        content.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height))
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { render() }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        if (!hasPermission) {
            tools.visibility = View.GONE
            content.addView(Button(activity).apply {
                setText(R.string.midi_library_grant)
                setOnClickListener { dismiss(); onPermission() }
            })
        }
        dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.midi_library_title)
            .setView(content)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.midi_library_browse) { _, _ -> dismiss(); onBrowse() }
            .create()
        dialog.setOnDismissListener { close() }
        dialog.show()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        content.requestFocus()
        if (hasPermission) refresh() else render()
    }

    private fun refresh() {
        if (closed || scanning || !hasPermission) return
        scanning = true
        failed = false
        entries = emptyList()
        render()
        val token = CancellationSignal()
        signal = token
        executor.execute {
            val result = runCatching { MidiLibrary.scan(activity.applicationContext, token) }
            activity.runOnUiThread {
                if (closed || signal !== token) return@runOnUiThread
                scanning = false
                failed = result.isFailure
                entries = result.getOrDefault(emptyList())
                if (!failed) onScanned(entries)
                render()
            }
        }
    }

    private fun render() {
        if (closed) return
        val filtered = MidiLibrary.filter(entries, search.text.toString())
        adapter.items = filtered
        adapter.notifyDataSetChanged()
        refresh.isEnabled = !scanning
        list.visibility = if (filtered.isEmpty()) View.GONE else View.VISIBLE
        val message = when {
            !hasPermission -> R.string.midi_library_permission
            scanning -> R.string.midi_library_scanning
            failed -> R.string.midi_library_scan_error
            entries.isEmpty() -> R.string.midi_library_empty
            filtered.isEmpty() -> R.string.midi_library_no_match
            else -> 0
        }
        status.visibility = if (message == 0) View.GONE else View.VISIBLE
        if (message != 0) status.setText(message)
    }

    fun dismiss() {
        close()
        if (::dialog.isInitialized) dialog.dismiss()
    }

    private fun close() {
        if (closed) return
        closed = true
        signal?.cancel()
        executor.shutdownNow()
    }

    private inner class EntryAdapter : BaseAdapter() {
        var items = emptyList<MidiLibrary.Entry>()
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = (convertView as? LinearLayout) ?: LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                minimumHeight = dp(52)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                addView(TextView(activity).apply { textSize = 15f; setTextColor(colors.ink) })
                addView(TextView(activity).apply { textSize = 12f; setTextColor(colors.muted) })
            }
            val entry = getItem(position)
            (row.getChildAt(0) as TextView).text = entry.name
            (row.getChildAt(1) as TextView).text = entry.folder
            return row
        }
    }
}
