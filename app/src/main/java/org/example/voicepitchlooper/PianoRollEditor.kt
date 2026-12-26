package org.example.voicepitchlooper

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.app.AlertDialog
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.SeekBar
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Compact grand-staff editor. The internal slot is a sixteenth note; the editing grid is selectable.
 *
 * The complete C1..B6 range uses true ledger-line positions. The staff gap and
 * notehead dimensions stay unchanged while the viewport is compact.
 */
class PianoRollEditor(
    private val activity: MainActivity,
    source: List<ScoreNote>,
    initialBpm: Double,
    private val onSave: (String, Double) -> Unit,
    carriedHistory: HistoryCarry? = null,
    private val onHistorySaved: (HistoryCarry) -> Unit
) {
    private val model = ScoreEditorModel(source).apply { ensureAtLeastBeats(ScoreParser.SLOTS_PER_BAR) }
    private var editorBpm = normalizeScoreBpm(initialBpm)
    private lateinit var tempoLabel: TextView
    private lateinit var tempoBar: SeekBar
    private lateinit var autoAdvanceCheck: CheckBox
    private lateinit var recordButton: Button
    private lateinit var recordFromSelectionButton: Button
    private var activeRecordButton: Button? = null
    private lateinit var recordingStatus: TextView
    private lateinit var applyButton: Button
    private lateinit var backButton: Button
    private val editButtons = mutableListOf<Button>()
    // Only explicit editing operations are undoable. Placing/dragging a single note
    // intentionally does not create a history entry; an uncommitted draft is
    // added once on exit when the score text actually changed.
    data class EditorSnapshot(
        val notes: List<ScoreNote>, val bpm: Double, val beat: Int, val octave: Int
    )
    /** A carried undo stack is valid only for the main screen score it came from. */
    data class HistoryCarry(
        val mainScoreText: String,
        val mainBpm: Double,
        val undoStates: List<EditorSnapshot>
    )
    private val undoHistory = java.util.ArrayDeque<EditorSnapshot>()
    private val maxUndoLevels = 30
    private val enteringScoreText = ScoreParser.serialize(source)
    private val enteringBpm = normalizeScoreBpm(initialBpm)
    private val initiallyDisplayedScore = ScoreParser.serialize(model.notes())
    private var appliedToMain = false
    // Baseline for each visit to the editing panel, not the initial dialog only.
    private var editingBaselineNotes = model.notes()
    private var editingBaselineBpm = editorBpm
    init {
        // Reopening the same score reuses the complete history, including any
        // draft saved when returning without tapping "変更を反映".
        // A different preset / text / BPM must not inherit a stale undo stack.
        if (carriedHistory?.mainScoreText == enteringScoreText &&
            carriedHistory.mainBpm == enteringBpm) {
            carriedHistory.undoStates.takeLast(maxUndoLevels).forEach { undoHistory.addLast(it) }
        }
    }
    private lateinit var undoButton: Button
    private lateinit var checkpointButton: Button
    private var recordingSnapshot: EditorSnapshot? = null
    private var recorder: MelodyRecorder? = null
    private var liveRecording: EditorRecordingPcm? = null
    private var liveRecordingOffsetMs = 0L
    private var recordingWarningDialog: AlertDialog? = null
    private var countInActive = false
    private var countdownToken = 0
    private var countdownPlayer: CountInClickPlayer? = null
    private lateinit var countdownDisplay: TextView
    private val recordUiStep = object : Runnable {
        override fun run() {
            val capture = recorder ?: return
            if (closed) return
            val timeBeats = capture.progressedBeats
            val cursor = (recordStartBeat + timeBeats.toInt() * gridSlots).coerceIn(0, ScoreParser.MAX_BEATS - gridSlots)
            var enlarged = false
            while (cursor >= model.size && model.size < ScoreParser.MAX_BEATS) {
                commitRecordingSnapshot()
                model.appendRests(minOf(16, ScoreParser.MAX_BEATS - model.size))
                enlarged = true
            }
            if (enlarged) {
                scoreView.refresh()
                updateScrollbar()
            }
            val nextSelection = cursor.coerceIn(0, model.size - 1)
            if (selected != nextSelection) {
                selected = nextSelection
                syncSelection()
            }
            val left = scoreView.gameLeadPixels + scoreView.beatLeft(selected)
            val fractional = (timeBeats - timeBeats.toInt()) * scoreView.beatWidth * gridSlots
            timeline.scrollTo((left + fractional.toInt() - timeline.width / 3).coerceAtLeast(0), 0)
            if (::mediaTrack.isInitialized) mediaTrack.invalidate()
            handler.postDelayed(this, 40L)
        }
    }
    private var recordStartBeat = 0
    private var closed = false

    private val preview = NotePreviewPlayer(activity)
    private var selected = 0
    private val editorSettings = activity.getSharedPreferences("utamaru_editor_settings", Context.MODE_PRIVATE)
    private var editingGridSlots = 4
    private var gameGridSlots = editorSettings.getInt("game_grid_slots", 4).let {
        if (it == 1 || it == 2 || it == 4) it else 4
    }
    private val gridSlots: Int get() = if (gameMode) gameGridSlots else editingGridSlots
    private val gridButtons = mutableListOf<Button>()
    private var gameMode = false
    private var returnToEditingAfterGameStop = false
    private var gameSystemBackCallback: OnBackInvokedCallback? = null
    // Persist screen-relative position globally, independent of score and orientation.
    private var gameBarFraction = editorSettings.getFloat("game_bar_fraction", 0.5f).let {
        if (it.isFinite()) it.coerceIn(0f, 1f) else 0.5f
    }
    private lateinit var scoreViewport: GameScoreViewport
    private lateinit var gameModeButton: Button
    private lateinit var editingControls: LinearLayout
    private lateinit var gameControls: LinearLayout
    private var editingScrollY = 0
    private lateinit var gamePlayButton: Button
    private lateinit var gameRecButton: Button
    private var gameRecording = false
    private var gameKey = 0
    private var keyFactor = 1.0
    private lateinit var keyLabel: TextView
    private val keyCache = TrainingKeyCache()
    private var keyProgress: AlertDialog? = null
    private var keyWorker: Thread? = null
    private fun setGameKey(value: Int) {
        if (gameCapture != null || keyWorker != null) return
        val next=value.coerceIn(-12,12)
        if (gameKey != next) {
            gameKey=next
            keyFactor=TrainingTranspose.ratio(next)
            gameTrace.clear()
            clearGameResult()
            scoreView.invalidate()
            scoreViewport.invalidate()
        }
        val title=trainingLabel("キー：", "Key: ", "升降調：")
        keyLabel.text=title+when {
            next==0 -> trainingLabel("±0（原曲）","±0 (Original)","±0（原調）")
            next>0 -> "+$next"
            else -> next.toString()
        }
    }
    private fun targetHz(slot: Int): Double? = model.noteAt(slot).frequency?.times(keyFactor)

    private fun cancelKeyPreparation() {
        keyWorker?.interrupt()
        keyWorker=null
        keyProgress?.dismiss()
        keyProgress=null
    }

    private fun prepareKey(token: Int, ready: (java.io.File?) -> Unit) {
        val song=gameBgm
        val source=song?.audioFile ?: song?.file
        val key=gameKey
        if (key==0 || source==null || !source.hasAudio) { ready(null);return }
        keyCache.find(source,key)?.let { ready(it);return }
        val reading = if (source.isVideo)
            trainingLabel("動画から音声を取り出しています…","Extracting audio from video…","正在擷取影片音訊…")
        else trainingLabel("音声を読み込んでいます…","Loading audio…","正在讀取音訊…")
        val message=trainingLabel("キー変更中…","Changing key…","正在升降調…")
        val elapsedLabel=trainingLabel("経過時間","Elapsed","已用時間")
        val startedAt=android.os.SystemClock.elapsedRealtime()
        fun readingText(seconds: Long) = "(1/2) $reading\n$elapsedLabel  ${seconds/60}:${(seconds%60).toString().padStart(2,'0')}"
        val popup=AlertDialog.Builder(activity).setMessage(readingText(0))
            .setNegativeButton(android.R.string.cancel) { _,_->cancelKeyPreparation() }.create()
        popup.setOnCancelListener { cancelKeyPreparation() }
        popup.setCanceledOnTouchOutside(false)
        keyProgress=popup
        popup.show()
        val ctx=activity.applicationContext
        keyCache.clear()
        val worker=Thread({
            val self=Thread.currentThread()
            var previous= -1
            var lastSecond=0L
            val result=runCatching {
                TrainingKeyCache.build(ctx,source,key) { percent ->
                    if(self.isInterrupted) throw java.util.concurrent.CancellationException()
                    if (percent < 0) {
                        val seconds=(android.os.SystemClock.elapsedRealtime()-startedAt)/1000L
                        if (seconds != lastSecond) {
                            lastSecond=seconds
                            handler.post { if (keyWorker===self) popup.setMessage(readingText(seconds)) }
                        }
                    } else if(percent!=previous) {
                        previous=percent
                        handler.post { if (keyWorker===self) popup.setMessage("(2/2) $message $percent%") }
                    }
                }
            }
            handler.post {
                if (keyWorker!==self) { result.getOrNull()?.delete();return@post }
                cancelKeyPreparation()
                if(closed || !gameMode || token!=gameStartToken || gameCapture!=null ||
                    gameKey!=key || (gameBgm?.audioFile ?: gameBgm?.file)!=source) {
                    result.getOrNull()?.delete()
                    return@post
                }
                result.fold(onSuccess={ file ->
                    keyCache.put(source,key,file)
                    ready(file)
                },onFailure={ e ->
                    bgmError(IllegalStateException(trainingLabel("キー変更に失敗しました。","Could not change key.","升降調失敗。")+
                        "\n"+(e.message ?: e.javaClass.simpleName)))
                })
            }
        },"TrainingKey")
        keyWorker=worker
        worker.start()
    }
    private lateinit var gamePlayRow: LinearLayout
    private lateinit var gameResultLabel: TextView
    private var gameResultAnimator: ValueAnimator? = null
    private val gameCountButtons = mutableListOf<Button>()
    private var commonGameCountInBeats = staffGameValidCount(
        editorSettings.getInt("game_count_in_beats", 4)) ?: 4
    private var gameCountInBeats = commonGameCountInBeats
    private fun selectGameCount(beats: Int, userSelection: Boolean = false) {
        if (gameCapture != null) return
        gameCountInBeats = staffGameValidCount(beats) ?: commonGameCountInBeats
        // Loading a song overrides the active value, not the common preference.
        if (userSelection) {
            commonGameCountInBeats = gameCountInBeats
            editorSettings.edit().putInt("game_count_in_beats", commonGameCountInBeats).apply()
        }
        gameCountButtons.forEachIndexed { index, b ->
            val active = STAFF_GAME_COUNT_OPTIONS[index] == gameCountInBeats
            b.setTextColor(if (active) blue else ink)
            b.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
            b.isSelected = active
        }
    }
    private var gameTolerancePercent = editorSettings.getInt("game_pitch_tolerance_percent", 3)
        .coerceIn(1, 15)
    private lateinit var gameToleranceBar: SeekBar
    private lateinit var gameToleranceLabel: TextView
    private var gameNoiseThresholdPercent = editorSettings.getInt("game_noise_threshold_percent", 100)
        .coerceIn(50, 500).let { 50 + (it - 50) / 5 * 5 }
    private lateinit var gameEchoCheck: CheckBox
    private fun trainingLabel(ja: String, en: String, zh: String) =
        when (activity.resources.configuration.locales[0].language) {
            "ja" -> ja
            "zh" -> zh
            else -> en
        }
    private lateinit var gameNoiseThresholdBar: SeekBar
    private lateinit var gameNoiseThresholdLabel: TextView
    private fun updateGameNoiseThresholdLabel() {
        gameNoiseThresholdLabel.text = activity.getString(R.string.staff_game_noise_threshold_percent,
            gameNoiseThresholdPercent)
    }
    private lateinit var gamePitchRangeButton: Button
    private fun updateGameToleranceLabel() {
        gameToleranceLabel.text = activity.getString(R.string.staff_game_tolerance_percent, gameTolerancePercent)
    }
    private var gameRangeDialog: AlertDialog? = null
    private var gameRangeMonitor: StaffGameRangePitchMonitor? = null
    private var gameRangeResume: (() -> Unit)? = null

    /** Reference table for the currently selected difficulty (the next play). */
    private fun showGamePitchRangeTable() {
        if (closed || !gameMode || gameCapture != null || gameRangeDialog != null) return
        val ratio = StaffGameTiming(editorBpm, model.size, gameCountInBeats,
            gameTolerancePercent).pitchToleranceRatio
        lateinit var rangeDialog: AlertDialog
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(colors.surface)
            setPadding(dp(12), dp(4), dp(12), 0)
        }
        val rangeRecordButton = Button(activity).apply {
            setText(R.string.range_record_start)
            isAllCaps = false
            isEnabled = false
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), 0, dp(8), 0)
        }
        val titleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(activity).apply {
                text = activity.getString(R.string.staff_game_range_title)
                textSize = 18f
                setTextColor(ink)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER_VERTICAL
                maxLines = 2
                setAutoSizeTextTypeUniformWithConfiguration(12, 18, 1,
                    android.util.TypedValue.COMPLEX_UNIT_SP)
            }, LinearLayout.LayoutParams(0, dp(44), 1f))
            addView(rangeRecordButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)))
            addView(Button(activity).apply {
                text = activity.getString(R.string.staff_game_range_close)
                isAllCaps = false
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(dp(12), 0, dp(12), 0)
                setOnClickListener { rangeDialog.dismiss() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)))
        }
        content.addView(titleRow)
        content.addView(TextView(activity).apply {
            text = activity.getString(R.string.staff_game_tolerance_percent, gameTolerancePercent)
            textSize = 16f
            setTextColor(ink)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
        })
        append(content, TextView(activity).apply {
            text = activity.getString(R.string.staff_game_range_note)
            textSize = 12f
            setTextColor(muted)
        }, 4)
        val status = TextView(activity).apply {
            textSize = 15f
            setTextColor(blue)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 1
            text = activity.getString(R.string.staff_game_range_listening)
        }
        append(content, status, 6)
        val rowHeight = dp(44)
        // Match the same reference frequencies used for the table and the game.
        val rowFrequencies = ArrayList<Double>(72)
        val rows = object : LinearLayout(activity) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            var detectedHz: Double? = null
                set(value) { field = value; invalidate() }
            init { orientation = VERTICAL; setWillNotDraw(false) }
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                // Keep the octave bands, then highlight every matching row.
                paint.color = colors.toolbar
                for (octave in 0 until 6 step 2) {
                    val top = (octave * 12 * rowHeight).toFloat()
                    canvas.drawRect(0f, top, width.toFloat(), top + 12 * rowHeight, paint)
                }
                val hz = detectedHz ?: return
                paint.color = Color.argb(80, 0, 200, 83)
                for (i in rowFrequencies.indices) {
                    if (staffGamePitchMatches(hz, rowFrequencies[i], ratio)) {
                        val top = (i * rowHeight).toFloat()
                        canvas.drawRect(0f, top, width.toFloat(), top + rowHeight, paint)
                    }
                }
            }
        }
        var lastTouch = 0L
        val scroll = object : ScrollView(activity) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                lastTouch = android.os.SystemClock.uptimeMillis()
                return super.dispatchTouchEvent(event)
            }
        }.apply {
            isVerticalScrollBarEnabled = true
            addView(rows)
        }
        fun hzText(hz: Double) = String.format(java.util.Locale.ROOT, "%.3f", hz)
        fun showInput(hz: Double?) {
            val valid = hz?.takeIf { it.isFinite() && it > 0.0 }
            rows.detectedHz = valid
            status.text = if (valid == null) activity.getString(R.string.staff_game_range_listening) else {
                val midi = 95 - staffGameRangeRow(valid).roundToInt()
                val note = pitchNames[Math.floorMod(midi, 12)] + (Math.floorDiv(midi, 12) - 1)
                activity.getString(R.string.staff_game_range_input, hzText(valid), note)
            }
            // Follow the detected pitch when it leaves the visible region, but
            // allow the user to browse the table without fighting auto-scroll.
            if (valid != null && scroll.height > 0 &&
                android.os.SystemClock.uptimeMillis() - lastTouch > 3000L) {
                val y = ((staffGameRangeRow(valid) + 0.5) * rowHeight).toInt()
                    .coerceIn(0, (rows.height - 1).coerceAtLeast(0))
                if (y < scroll.scrollY || y >= scroll.scrollY + scroll.height) {
                    scroll.scrollTo(0, (y - scroll.height / 2).coerceIn(0,
                        (rows.height - scroll.height).coerceAtLeast(0)))
                }
            }
        }
        var granted = false
        var activeButton: Button? = null
        var micReadyAt = 0L
        var micFailed = false
        fun visible() = !closed && gameMode && gameRangeDialog === rangeDialog && rangeDialog.isShowing
        var recording: RangeRecording? = null
        val normalText = rangeRecordButton.textColors
        fun finishRecording() {
            val session = recording ?: return
            recording = null
            if (gameRangeMonitor?.recording === session) gameRangeMonitor?.recording = null
            session.finish()
            rangeRecordButton.setText(R.string.range_record_start)
            rangeRecordButton.setTextColor(normalText)
        }
        rangeRecordButton.setOnClickListener {
            if (recording != null) {
                finishRecording()
                return@setOnClickListener
            }
            val monitor = gameRangeMonitor ?: return@setOnClickListener
            if (!visible() || activeButton != null || micFailed) return@setOnClickListener
            val session = RangeRecording(activity, gameNoiseThresholdPercent)
            recording = session
            monitor.recording = session
            rangeRecordButton.setText(R.string.range_record_stop)
            rangeRecordButton.setTextColor(Color.rgb(215, 45, 45))
            session.start { name ->
                activity.runOnUiThread {
                    if (recording === session) finishRecording()
                    val message = if (name == null) activity.getString(R.string.range_record_error)
                        else activity.getString(R.string.range_record_saved, name)
                    Toast.makeText(activity.applicationContext, message, Toast.LENGTH_LONG).show()
                }
            }
        }
        val resumeMic = object : Runnable {
            override fun run() {
                if (!visible() || !granted || activeButton != null || micFailed || gameRangeMonitor != null) return
                val wait = micReadyAt - android.os.SystemClock.uptimeMillis()
                if (wait > 0L) { handler.postDelayed(this, wait); return }
                lateinit var capture: StaffGameRangePitchMonitor
                capture = StaffGameRangePitchMonitor(onPitch = { hz ->
                    handler.post {
                        if (visible() && activeButton == null && gameRangeMonitor === capture &&
                            android.os.SystemClock.uptimeMillis() >= micReadyAt) {
                            rangeRecordButton.isEnabled = true
                            showInput(hz)
                        }
                    }
                }, onDone = { error ->
                    handler.post {
                        if (gameRangeMonitor === capture) {
                            finishRecording()
                            rangeRecordButton.isEnabled = false
                            gameRangeMonitor = null
                            if (visible() && error != null && activeButton == null) {
                                micFailed = true
                                rows.detectedHz = null
                                status.text = activity.getString(R.string.staff_game_range_mic_error)
                            } else gameRangeResume?.invoke()
                        }
                    }
                }, noiseThresholdPercent = gameNoiseThresholdPercent)
                gameRangeMonitor = capture
                try { capture.start() } catch (e: Exception) {
                    gameRangeMonitor = null
                    micFailed = true
                    status.text = activity.getString(R.string.staff_game_range_mic_error)
                }
            }
        }
        fun scheduleMic() {
            handler.removeCallbacks(resumeMic)
            if (visible() && granted && activeButton == null && !micFailed) handler.post(resumeMic)
        }
        fun resetActiveButton() {
            activeButton?.let {
                it.text = "▶"
                it.isSelected = false
                it.contentDescription = activity.getString(R.string.staff_game_range_play_note, it.tag as String)
            }
            activeButton = null
        }
        fun stopReference() {
            preview.silence()
            resetActiveButton()
            // Let queued playback drain before listening again, especially over Bluetooth.
            micReadyAt = android.os.SystemClock.uptimeMillis() + 250L
            showInput(null)
            if (!granted) status.text = activity.getString(R.string.staff_game_range_mic_permission)
            if (micFailed) status.text = activity.getString(R.string.staff_game_range_mic_error)
            scheduleMic()
        }
        val autoStop = Runnable { if (visible() && activeButton != null) stopReference() }
        fun toggleReference(button: Button, hz: Double, note: String) {
            if (!visible()) return
            handler.removeCallbacks(autoStop)
            if (activeButton === button) { stopReference(); return }
            resetActiveButton()
            finishRecording()
            rangeRecordButton.isEnabled = false
            activeButton = button
            button.text = "■"
            button.isSelected = true
            button.contentDescription = activity.getString(R.string.staff_game_range_stop_note, note)
            handler.removeCallbacks(resumeMic)
            gameRangeMonitor?.stop()
            rows.detectedHz = null
            status.text = activity.getString(R.string.staff_game_range_playing, note, hzText(hz))
            preview.play(hz, 10_000)
            handler.postDelayed(autoStop, 10_000L)
        }
        fun tableRow(values: List<String>, header: Boolean, previewHz: Double? = null): LinearLayout =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                if (header) setBackgroundColor(colors.toolbar)
                values.forEachIndexed { i, value ->
                    val cell = TextView(activity).apply {
                        text = value
                        textSize = 13f
                        setTextColor(ink)
                        gravity = if (i == 0) Gravity.CENTER else Gravity.CENTER_VERTICAL or Gravity.END
                        maxLines = 1
                        setHorizontallyScrolling(false)
                        setPadding(dp(3), dp(2), dp(3), dp(2))
                        if (header) setTypeface(null, Typeface.BOLD)
                        setAutoSizeTextTypeUniformWithConfiguration(9, 13, 1,
                            android.util.TypedValue.COMPLEX_UNIT_SP)
                    }
                    addView(cell, LinearLayout.LayoutParams(0, rowHeight, if (i == 0) 0.75f else 1f))
                    if (i == 0) {
                        val playView = if (previewHz == null) View(activity) else Button(activity).apply {
                            text = "▶"
                            textSize = 14f
                            isAllCaps = false
                            minWidth = 0
                            minimumWidth = 0
                            minHeight = 0
                            minimumHeight = 0
                            setPadding(0, 0, 0, 0)
                            gravity = Gravity.CENTER
                            tag = value
                            contentDescription = activity.getString(R.string.staff_game_range_play_note, value)
                            setOnClickListener { toggleReference(this, previewHz, value) }
                        }
                        addView(playView, LinearLayout.LayoutParams(dp(44), rowHeight))
                    }
                }
            }
        append(content, tableRow(listOf(
            activity.getString(R.string.staff_game_range_pitch),
            activity.getString(R.string.staff_game_range_center),
            activity.getString(R.string.staff_game_range_lower),
            activity.getString(R.string.staff_game_range_upper)
        ), header = true), 8)
        for (octave in 6 downTo 1) {
            for (name in pitchNames.reversed()) {
                val note = "$name$octave"
                val hz = ScoreParser.parse(note).single().frequency ?: continue
                rowFrequencies.add(hz)
                rows.addView(tableRow(listOf(note, hzText(hz), hzText(hz / ratio),
                    hzText(hz * ratio)), header = false, previewHz = hz))
            }
        }
        // Use all remaining dialog height for the scrollable rows. The title,
        // explanation, input status and column headings remain fixed above them.
        content.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        rangeDialog = AlertDialog.Builder(activity)
            .setView(content)
            .create()
        gameRangeDialog = rangeDialog
        gameRangeResume = { scheduleMic() }
        rangeDialog.setOnDismissListener {
            finishRecording()
            if (gameRangeDialog === rangeDialog) {
                gameRangeDialog = null
                gameRangeResume = null
                gameRangeMonitor?.stop()
                handler.removeCallbacks(resumeMic)
                handler.removeCallbacks(autoStop)
                preview.silence()
            }
        }
        rangeDialog.show()
        // Preserve the platform dialog width, but let the table fill the
        // available window height rather than reserving a bottom button panel.
        rangeDialog.window?.let { window ->
            window.setLayout(window.attributes.width, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        preview.silence()
        micReadyAt = android.os.SystemClock.uptimeMillis() + 250L
        status.text = activity.getString(R.string.staff_game_range_mic_permission)
        activity.ensureEditorMicrophonePermission {
            if (visible()) {
                granted = true
                if (activeButton == null) showInput(null)
                scheduleMic()
            }
        }
    }

    private var gameMatchedSlots = 0.0
    private val gameTempoButtons = mutableListOf<Button>()
    private var gameCapture: StaffGamePitchCapture? = null
    private var gameTiming: StaffGameTiming? = null
    private var gameRunning = false
    private var gameDisplayedSeconds = 0.0
    private var gameStartToken = 0
    private var gameRouteWarningDialog: AlertDialog? = null
    private val gameTrace = ArrayList<StaffGamePitchSpan>()
    private val gameHitEffects = StaffGameHitEffects()
    private val gameUiStep = object : Runnable {
        override fun run() {
            if (closed || !gameRunning) return
            if (gameTiming == null || gameCapture == null) return
            scoreViewport.invalidate()
            if (gameBgm != null && ::gameBgmTrack.isInitialized) invalidateTrainingTracks()
            scoreViewport.postOnAnimation(this)
        }
    }

    private fun setGamePlaybackUi() {
        if (!::gamePlayButton.isInitialized) return
        val busy = gameCapture != null
        gamePlayButton.isActivated = gameRunning && !gameRecording
        gamePlayButton.text = if (gamePlayButton.isActivated) "■Stop" else "▶Play"
        gamePlayButton.isEnabled = !busy || (gameRunning && !gameRecording)
        gameRecButton.isActivated = gameRunning && gameRecording
        gameRecButton.text = if (gameRecButton.isActivated) "■Stop" else "● REC＋Play"
        gameRecButton.isEnabled = !busy || (gameRunning && gameRecording)
        gameModeButton.isEnabled = !busy
        gridButtons.forEach { it.isEnabled = !busy }
        gameTempoButtons.forEach { it.isEnabled = !busy }
        keyLabel.isEnabled = !busy
        gameCountButtons.forEach { it.isEnabled = !busy }
        gameToleranceBar.isEnabled = !busy
        gameToleranceLabel.isEnabled = !busy
        gameEchoCheck.isEnabled = !busy
        gameNoiseThresholdBar.isEnabled = !busy
        gameNoiseThresholdLabel.isEnabled = !busy
        gamePitchRangeButton.isEnabled = !busy
        updateBgmUi()
        tempoLabel.isEnabled = !busy
        tempoBar.isEnabled = !busy
        if (busy) {
            scoreScrollbar.isEnabled = false
            scrollLeftButton.isEnabled = false
            scrollRightButton.isEnabled = false
        }
        updateScrollbar()
    }

    private fun appendGamePitch(timing: StaffGameTiming, from: Double, to: Double, hz: Double?) {
        appendStaffGamePitch(gameTrace, timing, from, to, hz) { slot -> targetHz(slot) }
        gameMatchedSlots += staffGameMatchedSlots(timing, from, to, hz) { slot -> targetHz(slot) }
        gameHitEffects.onPitch(timing, from, to, hz, gameTrace.lastOrNull(), SystemClock.uptimeMillis())
        scoreView.invalidate()
    }

    private fun clearGameResult() {
        gameResultAnimator?.removeAllUpdateListeners()
        gameResultAnimator?.cancel()
        gameResultAnimator = null
        if (::gameResultLabel.isInitialized) gameResultLabel.text = ""
    }

    private fun displayGameResult(percent: Double) {
        val value = percent.coerceIn(0.0, 100.0)
        val amount = value / 100.0
        val red = (128.0 + 127.0 * amount).roundToInt()
        val gray = (128.0 * (1.0 - amount)).roundToInt()
        gameResultLabel.setTextColor(ink)
        // Keep the localized caption legible while reserving space for the large number.
        val text = activity.getString(R.string.staff_game_sync_rate, value)
        val numberStart = text.indexOfFirst { it.isDigit() }
        val styled = SpannableString(text)
        if (numberStart > 0) styled.setSpan(RelativeSizeSpan(0.65f), 0, numberStart,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        // Keep the caption in the theme's normal text color; animate only the percentage.
        if (numberStart >= 0) styled.setSpan(ForegroundColorSpan(Color.rgb(red, gray, gray)),
            numberStart, styled.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        gameResultLabel.text = styled
    }

    private fun animateGameResult(percent: Double) {
        clearGameResult()
        if (closed || !gameMode) return
        val target = percent.coerceIn(0.0, 100.0)
        displayGameResult(0.0)
        if (target == 0.0) return
        gameResultAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1200L
            interpolator = DecelerateInterpolator()
            addUpdateListener { animation ->
                if (!closed && gameMode) {
                    displayGameResult(target * (animation.animatedValue as Float).toDouble())
                }
            }
            start()
        }
    }

    private var gameBgm: StaffGameBgm? = null
    private val gameBgmStore = StaffGameBgmStore(activity)
    private val trainingOutput = TrainingOutput(activity) { syncTrainingOutput() }
    private var positionOutput = trainingOutput.current()

    private fun syncTrainingOutput(): Boolean {
        if (closed || gameCapture != null || !gameMode) return true
        val target = trainingOutput.current()
        if (target == positionOutput) return true
        val current = gameBgm
        if (current != null) {
            if (!saveCurrentGameBgm()) return false
            val restored = try {
                current.copy(offsetMs = gameBgmStore.position(current.file, target),
                    audioStartMs = current.audioFile?.let { gameBgmStore.position(it, target) } ?: 0L)
            } catch (e: Exception) { errorToast(e); return false }
            positionOutput = target
            if (restored != current) {
                assignBgm(restored)
                invalidateTrainingTracks()
            }
        } else positionOutput = target
        return true
    }

    private fun trainingMediaNote() = trainingLabel(
        "Download・Music・Moviesフォルダ内の音声・動画ファイル\n" +
        "メディア再生位置などの各種設定はトレーニング開始(Play)時に保存されます。\n" +
        "メディア読み込み時、元のフォルダから無くなったメディアデータに対する設定データは自動的に削除されます。\n" +
        "メディア開始位置の設定はBTスピーカーやイヤホンなど各遅延に対応させるため、現在接続されている出力先ごとに保存・呼び出しが行われます。",
        "Audio and video files in Download, Music and Movies\n" +
        "Settings are saved when training starts (Play). Loading media clears settings for files missing from their original folders. " +
        "To compensate for latency, the start position is saved and recalled separately for each output, such as a Bluetooth speaker or headphones.",
        "Download、Music、Movies 資料夾中的音訊和影片檔案\n" +
        "開始訓練（Play）時會儲存播放位置等設定。載入媒體時會自動刪除已從原資料夾移除的檔案設定。" +
        "為補償延遲，會依目前的音訊輸出裝置（如藍牙喇叭或耳機）分別儲存和載入媒體開始位置。")
    // A still-open clip must not recreate a record deleted by a later library scan.
    private val missingTrainingKeys = mutableSetOf<String>()

    private fun cleanupMissingTrainingMedia(scan: StaffGameBgmScan) {
        // Refresh the URI even if the file was re-indexed. Preserve the saved
        // key on a missing or inaccessible track so the original cannot leak.
        val current = gameBgm
        if (current != null && current.audioKey != null && gameCapture == null) {
            val found = scan.entries.firstOrNull { !it.isVideo && it.key == current.audioKey }
            val audio = if (found != null && found.durationMs <= 0L && current.audioFile?.uri == found.uri)
                current.audioFile else found
            if (current.audioFile != audio) {
                gameBgm = current.copy(audioFile = audio, audioStartMs =
                    if (audio == null) 0L else if (current.audioFile != null) current.audioStartMs
                    else gameBgmStore.position(audio, positionOutput))
                updateBgmUi()
            }
        }
        missingTrainingKeys.removeAll(scan.presentKeys)
        val keys = gameBgmStore.savedKeys() + listOfNotNull(gameBgm?.file?.key)
        val missing = scan.missingKeys(keys)
        missingTrainingKeys.addAll(missing)
        try { notifyDeletedMedia(gameBgmStore.removeSaved(missing)) }
        catch (e: Exception) { errorToast(e) }
    }

    // Only the currently open clip could re-create an absent editor record on Apply.
    private var missingEditorKey: String? = null

    private fun cleanupMissingEditorMedia(entries: List<StaffGameBgmFile>) {
        // Use the entire successful scan, including an empty result, before UI filtering.
        val present = entries.mapTo(hashSetOf()) { it.key }
        missingEditorKey = editorMedia?.file?.takeUnless { it.volume == "recording" }
            ?.key?.takeUnless { it in present }
        try {
            val missing = mediaScoreStore.savedKeys() - present
            notifyDeletedMedia(mediaScoreStore.removeSaved(missing))
        } catch (e: Exception) { errorToast(e) }
    }

    private fun notifyDeletedMedia(deleted: Set<String>) {
        deleted.sorted().forEach { key ->
            Toast.makeText(activity, activity.getString(R.string.media_saved_data_deleted,
                savedMediaDisplayName(key)), Toast.LENGTH_SHORT).show()
        }
    }

    private fun notifyMediaSaved(file: StaffGameBgmFile) {
        Toast.makeText(activity, activity.getString(R.string.media_saved_data_saved, file.name),
            Toast.LENGTH_SHORT).show()
    }
    private lateinit var gameBgmTrack: GameBgmTrackView
    private lateinit var gameBgmAddButton: Button
    private lateinit var gameBgmRemoveButton: Button
    private lateinit var gameBgaView: StaffGameBgaView
    private lateinit var gameAudioStatus: TextView
    private lateinit var gameAudioChoose: Button
    private lateinit var gameAudioReset: Button
    private lateinit var gameAudioTrack: GameBgmTrackView
    private fun invalidateTrainingTracks() {
        gameBgmTrack.invalidate()
        if (::gameAudioTrack.isInitialized) gameAudioTrack.invalidate()
    }
    private lateinit var gameBgaControls: LinearLayout
    private lateinit var gameBgaLabel: TextView
    private lateinit var gameBgaBar: SeekBar
    private var gameBgmDialog: AlertDialog? = null
    private var gameBgmRequest = 0
    private fun scoreDurationMs(): Long = (model.size * 15000.0 / editorBpm).roundToLong()
    private fun updateBgmLead() {
        if (!::scoreView.isInitialized) return
        val offset = if (gameMode) gameBgm?.firstStartMs ?: 0L else if (liveRecording != null) liveRecordingOffsetMs else if (editorMedia != null) mediaOffsetMs else 0L
        val lead = staffGameBgmLeadingPixels(offset, scoreView.beatWidth, editorBpm)
        if (scoreView.updateGameLeadPixels(lead)) {
            scoreViewport.invalidate()
            updateScrollbar()
        }
    }
    private fun updateBgmUi() {
        if (!::gameBgmTrack.isInitialized) return
        gameAudioTrack.visibility = if (gameMode && gameBgm?.audioFile != null) View.VISIBLE else View.GONE
        gameBgmTrack.visibility = if (gameMode && gameBgm != null) View.VISIBLE else View.GONE
        updateBgmLead()
        invalidateTrainingTracks()
        if (!::gameBgmAddButton.isInitialized) return
        val available = gameCapture == null
        gameBgmAddButton.isEnabled = available
        gameBgmRemoveButton.isEnabled = available && gameBgm != null
        val video = gameBgm?.takeIf { gameMode && it.file.isVideo }
        if (::gameBgaControls.isInitialized) {
            gameBgaControls.visibility = if (video != null) View.VISIBLE else View.GONE
            gameAudioChoose.isEnabled = available && video != null
            gameAudioReset.isEnabled = available && video?.audioKey != null
            gameAudioStatus.text = when {
                video == null -> ""
                video.audioMissing -> activity.getString(R.string.training_audio_missing) +
                    "\n" + savedMediaDisplayName(requireNotNull(video.audioKey))
                video.audioFile != null -> activity.getString(R.string.training_audio_using, video.audioFile.name)
                video.file.hasAudio -> activity.getString(R.string.training_audio_original)
                else -> activity.getString(R.string.training_audio_silent)
            }
            gameBgaBar.isEnabled = available
            gameBgaLabel.isEnabled = available
            val transparency = video?.bgaTransparency ?: 50
            gameBgaBar.progress = transparency / 5
            gameBgaLabel.text = activity.getString(R.string.staff_bga_transparency, transparency)
            gameBgaBar.contentDescription = gameBgaLabel.text
        }
        if (::gameBgaView.isInitialized) {
            gameBgaView.configure(video)
            gameBgaView.prepareVideo(video?.takeIf {
                available && !closed && !it.audioMissing && it.bgaTransparency < 100
            }?.file)
        }
    }
    private fun assignBgm(value: StaffGameBgm?) {
        gameBgm = value?.copy(offsetMs = staffGameBgmOffset(value.offsetMs, value.durationMs, scoreDurationMs()))
        gameTrace.clear()
        clearGameResult()
        updateBgmUi()
        scoreViewport.invalidate()
        scoreView.invalidate()
    }
    private fun changeGameAudio(audio: StaffGameBgmFile?, positionMs: Long = 0L) {
        val current = gameBgm ?: return
        if (closed || !gameMode || gameCapture != null || !current.file.isVideo || audio?.isVideo == true) return
        if (audio == null && !saveCurrentGameBgm()) return
        keyCache.clear()
        gameBgm = current.copy(audioKey = audio?.key, audioFile = audio, audioStartMs = positionMs)
        if (!saveCurrentGameBgm()) gameBgm = current
        else {
            gameTrace.clear()
            clearGameResult()
            scoreViewport.invalidate()
            scoreView.invalidate()
        }
        updateBgmUi()
    }

    private fun chooseGameBgm(audioOnly: Boolean = false) {
        if (audioOnly && gameBgm?.file?.isVideo != true) return
        val title = if (audioOnly) R.string.training_audio_choose else R.string.staff_bgm_add
        if (closed || !gameMode || gameCapture != null) return
        val request = ++gameBgmRequest
        activity.ensureGameMediaPermission {
            if (closed || !gameMode || request != gameBgmRequest || gameCapture != null) return@ensureGameMediaPermission
            val loading = AlertDialog.Builder(activity).setTitle(title)
                .setMessage(R.string.staff_bgm_scanning).setNegativeButton(android.R.string.cancel) { _, _ -> gameBgmRequest++ }.create()
            loading.setOnCancelListener { gameBgmRequest++ }
            gameBgmDialog = loading
            loading.setOnDismissListener { if (gameBgmDialog === loading) gameBgmDialog = null }
            loading.show()
            Thread({
                val result = runCatching { StaffGameBgmLibrary.scanWithCoverage(activity.applicationContext) }
                handler.post {
                    if (closed || !gameMode || request != gameBgmRequest || gameCapture != null) return@post
                    loading.dismiss()
                    gameBgmDialog = null
                    result.fold(onSuccess = { scan ->
                        cleanupMissingTrainingMedia(scan)
                        val entries = if (audioOnly) scan.entries.filterNot { it.isVideo } else scan.entries
                        if (audioOnly && entries.isEmpty()) {
                            AlertDialog.Builder(activity).setTitle(title)
                                .setMessage(R.string.training_audio_folders)
                                .setPositiveButton(android.R.string.ok, null).show()
                        } else if (entries.isEmpty()) {
                            AlertDialog.Builder(activity).setTitle(title)
                                .setMessage(activity.getString(R.string.staff_bgm_no_files) + "\n\n" +
                                    trainingMediaNote())
                                .setPositiveButton(android.R.string.ok, null).show()
                        } else showGameBgmList(entries, request, audioOnly, title)
                    }, onFailure = { bgmError(it) })
                }
            }, "utamaru-game-bgm-library").start()
        }
    }
    private fun showGameBgmList(entries: List<StaffGameBgmFile>, request: Int, audioOnly: Boolean, title: Int) {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(4))
        }
        val note = TextView(activity).apply {
            text = if (audioOnly) activity.getString(R.string.training_audio_folders) else trainingMediaNote()
            textSize = 12f; setTextColor(muted)
            setPadding(0, dp(4), 0, dp(8))
        }
        val search = EditText(activity).apply {
            setSingleLine(true); setHint(R.string.midi_library_search); textSize = 15f
        }
        content.addView(search)
        val list = android.widget.ListView(activity)
        var visible = entries
        val adapter = android.widget.ArrayAdapter<String>(activity, android.R.layout.simple_list_item_1,
            visible.map { "${it.name}\n${it.folder}" }.toMutableList())
        list.addHeaderView(note, null, false)
        list.adapter = adapter
        content.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            minOf(dp(380), activity.resources.displayMetrics.heightPixels * 48 / 100)))
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString()?.trim().orEmpty()
                visible = entries.filter { it.name.contains(q, true) || it.folder.contains(q, true) }
                adapter.clear(); adapter.addAll(visible.map { "${it.name}\n${it.folder}" })
                adapter.notifyDataSetChanged()
            }
        })
        val chooser = AlertDialog.Builder(activity).setTitle(title)
            .setView(content).setNegativeButton(android.R.string.cancel, null).create()
        gameBgmDialog = chooser
        chooser.setOnDismissListener { if (gameBgmDialog === chooser) gameBgmDialog = null }
        list.setOnItemClickListener { _, _, position, _ ->
            val item = visible.getOrNull(position - list.headerViewsCount) ?: return@setOnItemClickListener
            if (closed || !gameMode || request != gameBgmRequest || gameCapture != null) return@setOnItemClickListener
            // Changing BGM is also a release of the current file. Save before
            // looking up the next file, including when it has the same key.
            if (!syncTrainingOutput() || !saveCurrentGameBgm()) return@setOnItemClickListener
            val requestedOutput = positionOutput
            chooser.dismiss()
            val loading = AlertDialog.Builder(activity).setMessage(R.string.staff_bgm_opening)
                .setNegativeButton(android.R.string.cancel) { _, _ -> gameBgmRequest++ }.create()
            loading.setOnCancelListener { gameBgmRequest++ }
            gameBgmDialog = loading
            loading.setOnDismissListener { if (gameBgmDialog === loading) gameBgmDialog = null }
            loading.show()
            Thread({
                val result = runCatching {
                    val file = StaffGameBgmLibrary.resolve(activity.applicationContext, item)
                    val saved = if (audioOnly) null else gameBgmStore.load(file, requestedOutput)
                    val key = saved?.audioKey
                    val audio = if (key == null) null else entries.firstOrNull { !it.isVideo && it.key == key }
                    val resolved = audio?.let {
                        runCatching { StaffGameBgmLibrary.resolve(activity.applicationContext, it) }.getOrNull()
                    }
                    val position = when {
                        audioOnly -> gameBgmStore.position(file, requestedOutput)
                        resolved != null -> gameBgmStore.position(resolved, requestedOutput)
                        else -> 0L
                    }
                    Triple(file, saved?.copy(audioFile = resolved, audioStartMs = position), position)
                }
                handler.post {
                    if (closed || !gameMode || request != gameBgmRequest || gameCapture != null) return@post
                    loading.dismiss(); gameBgmDialog = null
                    result.fold(onSuccess = { (file, saved, position) ->
                        if (audioOnly) {
                            changeGameAudio(file, if (requestedOutput == positionOutput) position else gameBgmStore.position(file, positionOutput))
                        } else if (saved != null && staffGameNeedsScoreConfirmation(
                                gameBgm != null, model.notes(), saved.notes)) {
                            showGameScoreConfirmation(file, saved, request)
                        } else {
                            loadGameBgm(file, saved, replaceScore = true)
                        }
                    }, onFailure = { bgmError(it) })
                }
            }, "utamaru-game-bgm-open").start()
        }
        chooser.show()
        chooser.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
    }
    private fun showGameScoreConfirmation(file: StaffGameBgmFile, saved: StaffGameSavedScore, request: Int) {
        val confirmation = AlertDialog.Builder(activity)
            .setTitle(R.string.staff_bgm_restore_score_title)
            .setMessage(activity.getString(R.string.staff_bgm_restore_score_message, file.name))
            .setPositiveButton(R.string.staff_bgm_restore_score_yes) { _, _ ->
                if (!closed && gameMode && request == gameBgmRequest && gameCapture == null)
                    loadGameBgm(file, saved, replaceScore = true)
            }
            .setNegativeButton(R.string.staff_bgm_restore_score_keep) { _, _ ->
                if (!closed && gameMode && request == gameBgmRequest && gameCapture == null)
                    loadGameBgm(file, saved, replaceScore = false)
            }
            .setCancelable(false).create()
        gameBgmDialog = confirmation
        confirmation.setOnDismissListener { if (gameBgmDialog === confirmation) gameBgmDialog = null }
        confirmation.show()
    }

    private fun loadGameBgm(file: StaffGameBgmFile, saved: StaffGameSavedScore?, replaceScore: Boolean) {
        keyCache.clear()
        setGameKey(gameBgmStore.trainingKey(file))
        val restoredOffset = gameBgmStore.position(file, positionOutput)
        val restoredAudio = saved?.audioFile?.let { gameBgmStore.position(it, positionOutput) } ?: 0L
        val next = staffGameResolveBgmSettings(
            model.notes(), editorBpm, gameCountInBeats, commonGameCountInBeats, saved, replaceScore)
        // Capture the actual draft before changing notes or BPM. Avoid duplicate undo points.
        val scoreChanged = next.notes != model.notes()
        if (scoreChanged || next.bpm != editorBpm) remember(snapshot())
        // Detach the outgoing BGM before changing duration/tempo, so it cannot be clamped
        // using the incoming score's settings. It was already saved before the lookup.
        gameBgm = null
        if (scoreChanged) {
            // Both panels share the score. Detach the old editor track on replacement.
            if (editorMedia != null) mediaRemove()
            model.restoreNotes(next.notes)
            selected = 0
        }
        updateTempo(next.bpm)
        selectGameCount(next.countInBeats)
        refreshScore()
        timeline.scrollTo(0, 0)
        updateUndoButton()
        assignBgm(StaffGameBgm(file, restoredOffset, saved?.bgaTransparency ?: 50,
            saved?.audioKey, saved?.audioFile, restoredAudio))
        if (!scoreChanged) confirmEditorOffset(saved?.copy(offsetMs = restoredOffset))
    }

    private fun confirmEditorOffset(saved: StaffGameSavedScore?) {
        val clip = editorMedia ?: return
        if (clip.file.volume == "recording") return
        val bgm = gameBgm ?: return
        val target = mediaOffsetMs
        if (saved != null && saved.offsetMs == target) return
        val request = gameBgmRequest
        val allowed = staffGameBgmOffset(target, bgm.durationMs, scoreDurationMs())
        val message = activity.getString(R.string.training_align_positions, target, bgm.offsetMs)
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.training_align_title)
            .setMessage(if (allowed == target) message else
                message + "\n\n" + activity.getString(R.string.training_align_limit, allowed))
            .setPositiveButton(R.string.training_align_apply) { _, _ ->
                if (!closed && gameMode && request == gameBgmRequest && gameCapture == null &&
                    gameBgm === bgm && editorMedia === clip) setBgmOffset(allowed)
            }
            .setNegativeButton(R.string.training_align_keep, null)
            .setCancelable(false).create()
        gameBgmDialog = dialog
        dialog.setOnDismissListener { if (gameBgmDialog === dialog) gameBgmDialog = null }
        dialog.show()
    }

    private fun bgmError(error: Throwable) {
        if (!closed) AlertDialog.Builder(activity).setTitle(R.string.staff_bgm_error)
            .setMessage(error.message ?: error.javaClass.simpleName).setPositiveButton(android.R.string.ok, null).show()
    }
    private fun saveCurrentGameBgm(): Boolean {
        val bgm = gameBgm ?: return true
        // The same model is edited in both panels. It is also safe to save while
        // game capture is active: capture only reads the score and its settings.
        return try {
            gameBgmStore.save(bgm, model.notes(), editorBpm, gameCountInBeats, missingTrainingKeys, positionOutput, gameKey)
                .forEach { notifyMediaSaved(it) }
            true
        } catch (e: Exception) {
            errorToast(e)
            false
        }
    }
    private fun removeGameBgm() {
        if (closed || !gameMode || gameCapture != null) return
        if (saveCurrentGameBgm()) {
            keyCache.clear()
            setGameKey(0)
            assignBgm(null)
            selectGameCount(commonGameCountInBeats)
        }
    }
    private fun setBgmOffset(ms: Long, secondary: Boolean = false) {
        val bgm = gameBgm ?: return
        val file = if (secondary) (bgm.audioFile ?: return) else bgm.file
        val next = staffGameBgmOffset(ms, file.durationMs, scoreDurationMs())
        if (next == (if (secondary) bgm.audioStartMs else bgm.offsetMs)) return
        gameBgm = if (secondary) bgm.copy(audioStartMs = next) else bgm.copy(offsetMs = next)
        updateBgmLead()
        if (gameTrace.isNotEmpty() || gameResultLabel.text.isNotEmpty()) {
            gameTrace.clear(); clearGameResult(); scoreViewport.invalidate(); scoreView.invalidate()
        }
        invalidateTrainingTracks()
    }
    private fun askBgmOffset(secondary: Boolean) {
        val bgm = gameBgm ?: return
        if (gameCapture != null || (secondary && bgm.audioFile == null)) return
        val position = if (secondary) bgm.audioStartMs else bgm.offsetMs
        val field = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setSingleLine(true)
            setText(String.format(java.util.Locale.US, "%.3f", position / 1000.0))
            setSelectAllOnFocus(true)
        }
        val popup = AlertDialog.Builder(activity).setTitle(if (secondary) R.string.training_audio_position else R.string.staff_bgm_offset_title)
            .setMessage(if (secondary) R.string.training_audio_note else R.string.staff_bgm_offset_note).setView(field)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok, null).create()
        popup.setOnShowListener {
            popup.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val seconds = field.text.toString().trim().replace('−', '-').replace('－', '-')
                    .replace(',', '.').toDoubleOrNull()
                if (seconds == null || !(seconds * 1000.0).isFinite()) {
                    field.error = activity.getString(R.string.editor_media_position_invalid)
                    return@setOnClickListener
                }
                val ms = (seconds * 1000.0).roundToLong()
                popup.dismiss()
                if (closed || !gameMode || gameCapture != null) return@setOnClickListener
                setBgmOffset(ms, secondary)
                updateBgmUi()
                if (ms < 0L || position < 0L) revealMediaLead(true)
                if (gameBgm?.audioKey != null) saveCurrentGameBgm()
            }
        }
        popup.show()
    }

    // Numeric placement should reveal the lead-in even after the IME resizes
    // the viewport. Dragging retains its existing scroll behaviour.
    private fun revealMediaLead(training: Boolean) {
        timeline.scrollTo(0, 0)
        scoreView.refresh()
        val token = mediaScrollToken
        timeline.postOnAnimation {
            if (token == mediaScrollToken && !closed && gameMode == training && gameCapture == null &&
                mediaPreview == null && scoreMediaPreview == null && !playbackRunning) {
                timeline.scrollTo(0, 0)
                scoreViewport.invalidate()
                if (training) invalidateTrainingTracks() else mediaTrack.invalidate()
                updateScrollbar()
            }
        }
    }
    /** One lightweight clip, drawn in the exact same time coordinate as the staff. */
    private inner class GameBgmTrackView(context: Context, private val secondary: Boolean = false) : View(context) {
        // Cache the secondary projection so playback drawing does not allocate per frame.
        private var source: StaffGameBgm? = null
        private var projected: StaffGameBgm? = null
        private fun track(): StaffGameBgm? {
            val main = gameBgm ?: return null
            if (!secondary) return main
            if (source !== main) {
                source = main
                projected = main.audioFile?.let { StaffGameBgm(it, main.audioStartMs) }
            }
            return projected
        }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var downX = 0f
        private var downOffset = 0L
        private var dragging = false
        private var clipTouched = false
        private var cachedBgm: StaffGameBgm? = null
        private var cachedInfo = ""
        private fun pixelsPerMs() = staffGamePixelsPerMs(scoreView.beatWidth, editorBpm)
        private fun firstNoteX(): Double = if (gameRunning && gameTiming != null) {
            scoreViewport.barCenterX() - gameTiming!!.slotAt(gameDisplayedSeconds) * scoreView.beatWidth
        } else (timeline.left + scoreView.left + scoreView.gameLeadPixels + scoreView.beatLeft(0) - timeline.scrollX).toDouble()
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val bgm = track() ?: return
            canvas.drawColor(colors.panel)
            val scale = pixelsPerMs()
            val zero = firstNoteX()
            val start = zero + bgm.offsetMs * scale
            val end = start + bgm.durationMs * scale
            paint.color = muted; paint.textSize = dp(11).toFloat()
            if (cachedBgm != bgm) {
                cachedBgm = bgm
                cachedInfo = activity.getString(if (secondary) R.string.training_audio_info else R.string.staff_bgm_track_info, bgm.offsetMs / 1000.0, bgm.durationMs / 1000.0)
            }
            val left = start.coerceIn(0.0, width.toDouble()).toFloat()
            val right = end.coerceIn(0.0, width.toDouble()).toFloat()
            val top = 0f; val bottom = (height - dp(18)).toFloat()
            if (right > left && bottom > top) {
                paint.color = colors.selection
                canvas.drawRect(left, top, right, bottom, paint)
                paint.color = blue; paint.strokeWidth = dp(2).toFloat()
                // Do not draw a false boundary when the clip extends offscreen.
                if (start >= 0.0 && start <= width) canvas.drawLine(left, top, left, bottom, paint)
                if (end >= 0.0 && end <= width) canvas.drawLine(right, top, right, bottom, paint)
                val save = canvas.save()
                canvas.clipRect(left, top, right, bottom)
                paint.color = ink; paint.textSize = dp(12).toFloat()
                canvas.drawText(bgm.file.name, left + dp(5), top + dp(16), paint)
                canvas.restoreToCount(save)
            }
            paint.color = muted; paint.textSize = dp(11).toFloat()
            canvas.drawText(cachedInfo, dp(5).toFloat(), bottom + dp(13), paint)
        }
        override fun performClick(): Boolean { super.performClick(); askBgmOffset(secondary); return true }
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (gameCapture != null) return true
            val bgm = track() ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x; downOffset = bgm.offsetMs; dragging = false
                    val start = firstNoteX() + bgm.offsetMs * pixelsPerMs()
                    clipTouched = event.y < height - dp(18) && event.x >= start - dp(8) &&
                        event.x <= start + bgm.durationMs * pixelsPerMs() + dp(8)
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (clipTouched && event.pointerCount == 1) {
                        val dx = event.x - downX
                        if (abs(dx) >= dp(3)) dragging = true
                        // The lead-in grows/shrinks with the clip. Use the original
                        // offset and finger displacement, not the moving score origin,
                        // to avoid feedback or jumps when crossing score zero.
                        if (dragging) setBgmOffset(downOffset + (dx / pixelsPerMs()).roundToLong(), secondary)
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    if (!dragging) performClick() else if (gameBgm?.audioKey != null) saveCurrentGameBgm()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> { parent?.requestDisallowInterceptTouchEvent(false); return true }
            }
            return true
        }
    }

    // Media score import is independent of training BGM and microphone recording.
    private var editorMedia: EditorMediaClip? = null
    private var mediaOffsetMs = 0L
    private var mediaPositionLocked = false
    private val mediaOffsetButtons = mutableListOf<Button>()
    private val mediaScoreStore = EditorMediaScoreStore(activity)
    private var mediaThreshold = editorSettings.getInt("media_score_rms_milli", 50).coerceIn(1, 100)
    private var mediaPreview: EditorMediaPreview? = null
    private var scoreMediaPreview: EditorScoreMediaPreview? = null
    private var selectionRepeat: EditorSelectionRepeat? = null
    private val repeatEditButtons = mutableListOf<Button>()
    private val repeatDisabledViews = linkedMapOf<View, Boolean>()
    private lateinit var editorSurface: ExpandedSliderTouchSurface
    private var repeatScrollX = 0

    // Only the stop button and direct note-editing controls remain usable.
    // Snapshot enabled states rather than enabling everything on exit.
    private fun setSelectionRepeatLock(locked: Boolean) {
        if (locked) {
            repeatScrollX = timeline.scrollX
            val allowed: Set<View> = repeatEditButtons.toSet() + mediaRepeatButton
            fun visit(view: View) {
                if (view is ViewGroup) {
                    for (i in 0 until view.childCount) visit(view.getChildAt(i))
                } else if (view !== scoreView && view !in allowed &&
                    (view is Button || view is CheckBox || view is SeekBar ||
                        view.isClickable || view.isLongClickable || view === mediaTrack)) {
                    repeatDisabledViews[view] = view.isEnabled
                    view.isEnabled = false
                    view.clearFocus()
                }
            }
            visit(editorSurface)
            dialog.setCancelable(false)
        } else {
            for ((view, enabled) in repeatDisabledViews) view.isEnabled = enabled
            repeatDisabledViews.clear()
            dialog.setCancelable(true)
            if (!closed) {
                updateUndoButton()
                updateScrollbar()
            }
        }
    }
    private var mediaTask: Thread? = null
    private var mediaTaskDialog: AlertDialog? = null
    private var mediaChooserDialog: AlertDialog? = null
    private var mediaRequest = 0
    private var mediaPlaybackSlot = 0.0
    private lateinit var mediaTrack: EditorMediaTrackView
    private lateinit var mediaActionRow: LinearLayout
    private lateinit var mediaLoadButton: Button
    private lateinit var mediaRemoveButton: Button
    private lateinit var mediaPlayButton: Button
    private lateinit var mediaRepeatButton: Button
    private lateinit var mediaGenerateButton: Button
    private lateinit var mediaRedetectLeftButton: Button
    private lateinit var mediaRedetectRightButton: Button
    private lateinit var mediaRangeButton: Button
    private lateinit var mediaNormalActions: LinearLayout
    private lateinit var mediaRangeActions: LinearLayout
    private lateinit var mediaRangeStatus: TextView
    private lateinit var mediaRangeConfirm: Button
    private lateinit var mediaRangeCancel: Button
    private var mediaRangeSelection: EditorMediaDetectionRange? = null
    private val mediaRangeDisabledViews = linkedMapOf<View, Boolean>()
    private lateinit var mediaThresholdLabel: TextView
    private lateinit var mediaDetails: LinearLayout
    private lateinit var mediaHelpLabel: TextView
    private var mediaResumeAt: Long? = null
    private var mediaScrollToken = 0L
    private var mediaDragging = false
    private var mediaPanningScore = false
    private val mediaResumeStep = Runnable {
        val at = mediaResumeAt
        mediaResumeAt = null
        if (at != null && !closed && !gameMode && recorder == null && !countInActive) {
            startMediaPreview(at)
            if (mediaPreview == null) mediaUpdateUi()
        }
    }
    private val mediaUiStep = object : Runnable {
        override fun run() {
            val p = mediaPreview ?: return
            if (closed || gameMode) return
            mediaPlaybackSlot = p.positionMs() * editorBpm / 15000.0
            if (timeline.width > 0 && !mediaPanningScore) {
                val x = scoreView.gameLeadPixels + scoreView.playheadX(mediaPlaybackSlot)
                val limit = (scoreView.scoreRight() - timeline.width).coerceAtLeast(0)
                timeline.scrollTo((x - timeline.width / 2).coerceIn(0,limit),0)
            }
            scoreView.invalidate();mediaTrack.invalidate()
            scoreView.postOnAnimation(this)
        }
    }
    private fun mediaBusy() = countInActive || recorder != null || mediaTask != null || gameMode || closed
    private fun mediaDisplaySlots(): Int {
        if (liveRecording != null) return 0 // Recording extends the score on its own sample clock.
        val clip = editorMedia ?: return 0
        if (gameMode) return 0
        val end = (mediaOffsetMs + clip.durationMs).coerceAtLeast(0L)
        val bars = kotlin.math.ceil(end * editorBpm / 240000.0).toInt().coerceIn(1, ScoreParser.MAX_BEATS / 16)
        return bars * 16
    }
    private fun mediaUpdateUi() {
        if (!::mediaTrack.isInitialized) return
        val shown = !gameMode && editorMedia != null && liveRecording == null
        mediaTrack.visibility = if (shown || (!gameMode && liveRecording != null)) View.VISIBLE else View.GONE
        if (::mediaActionRow.isInitialized) mediaActionRow.visibility = if (shown) View.VISIBLE else View.GONE
        if (::mediaDetails.isInitialized) mediaDetails.visibility = if (shown) View.VISIBLE else View.GONE
        if (::mediaHelpLabel.isInitialized) {
            mediaHelpLabel.visibility = if (shown) View.VISIBLE else View.GONE
            mediaHelpLabel.text = activity.getString(if (mediaPositionLocked)
                R.string.editor_media_help_locked else R.string.editor_media_help)
        }
        mediaTrack.contentDescription = activity.getString(if (mediaPositionLocked)
            R.string.editor_media_drag_locked else R.string.editor_media_drag)
        if (::mediaRemoveButton.isInitialized) mediaRemoveButton.isEnabled = shown && !mediaBusy() && selectionRepeat == null
        if (::mediaLoadButton.isInitialized) mediaLoadButton.isEnabled = !mediaBusy() && selectionRepeat == null
        if (::mediaPlayButton.isInitialized) {
            updateMediaPlayButton()
            mediaPlayButton.isEnabled = shown && !mediaBusy() && selectionRepeat == null
        }
        updateMediaRepeatButton()
        for (button in mediaOffsetButtons) {
            button.isEnabled = shown && !mediaBusy() && selectionRepeat == null && mediaRangeSelection == null
        }
        if (::mediaRedetectLeftButton.isInitialized) mediaRedetectLeftButton.isEnabled = shown && !mediaBusy()
        if (::mediaRedetectRightButton.isInitialized) mediaRedetectRightButton.isEnabled = shown && !mediaBusy()
        if (::mediaGenerateButton.isInitialized) mediaGenerateButton.isEnabled = shown && !mediaBusy() && selectionRepeat == null && mediaRangeSelection == null
        if (::mediaRangeButton.isInitialized) mediaRangeButton.isEnabled = shown && !mediaBusy() && selectionRepeat == null && mediaRangeSelection == null
        scoreView.updateMediaDisplaySlots(mediaDisplaySlots())
        updateBgmLead()
        mediaTrack.invalidate();scoreView.invalidate();updateScrollbar()
    }
    private fun mediaStopPreview(clearResume: Boolean = true) {
        if (mediaPreview == null && mediaResumeAt == null) return
        if (clearResume) { mediaResumeAt = null; handler.removeCallbacks(mediaResumeStep) }
        val p = mediaPreview
        mediaPreview = null
        p?.stop()
        if (::scoreView.isInitialized) { scoreView.removeCallbacks(mediaUiStep); scoreView.invalidate() }
        if (::mediaTrack.isInitialized) mediaTrack.invalidate()
        updateMediaPlayButton()
    }
    private fun updateMediaPlayButton() {
        if (!::mediaPlayButton.isInitialized) return
        mediaPlayButton.isActivated = mediaPreview != null || mediaResumeAt != null
        mediaPlayButton.text = activity.getString(
            if (mediaPlayButton.isActivated) R.string.editor_media_stop else R.string.editor_media_play)
    }
    private fun mediaSuspendForAdjustment() {
        mediaPreview?.let { mediaResumeAt = it.positionMs().roundToLong() }
        mediaStopPreview(false)
        handler.removeCallbacks(mediaResumeStep)
        if (mediaResumeAt != null && !mediaDragging) handler.postDelayed(mediaResumeStep, 220L)
    }
    // When the clip head is visible, leave the lead-in on screen. The
    // original scroll anchor also makes reversing a drag deterministic.
    private fun waveformScrollTarget(anchor: Int, initialLead: Int, lead: Int,
                                     headVisible: Boolean, origin: Int, positiveOffset: Int): Int {
        if (!headVisible) return (anchor + lead - initialLead).coerceAtLeast(0)
        return minOf(anchor, origin + positiveOffset).coerceAtLeast(0)
    }

    // Position lock changes the waveform gesture only. Explicit offset edits
    // (numeric input and fine-adjustment buttons) remain available.
    private fun mediaSetOffset(value: Long, numeric: Boolean = false, dragScroll: Int? = null,
                               dragLead: Int = 0, headVisible: Boolean = false) {
        if (selectionRepeat != null || mediaRangeSelection != null || mediaBusy()) return
        val clip = editorMedia ?: return
        val next = value.coerceIn(1L-clip.durationMs, (ScoreParser.MAX_BEATS*15000.0/editorBpm).roundToLong()-1)
        if (next == mediaOffsetMs) {
            if (numeric && next < 0 && mediaPreview == null && scoreMediaPreview == null && !playbackRunning)
                revealMediaLead(false)
            return
        }
        mediaSuspendForAdjustment()
        val oldLead = scoreView.gameLeadPixels
        val previousOffset = mediaOffsetMs
        mediaOffsetMs = next
        scoreMediaPreview?.setOffset(next)
        updateSelectionRepeat()
        mediaUpdateUi()
        if (numeric && (next < 0 || previousOffset < 0) && mediaResumeAt == null &&
            mediaPreview == null && scoreMediaPreview == null && !playbackRunning) {
            revealMediaLead(false)
            return
        }
        if (dragScroll != null) {
            val origin = timeline.left + scoreView.left + scoreView.beatLeft(0)
            val positive = (next.coerceAtLeast(0L) * staffGamePixelsPerMs(scoreView.beatWidth, editorBpm)).roundToInt()
            val target = waveformScrollTarget(dragScroll, dragLead, scoreView.gameLeadPixels,
                headVisible, origin, positive)
            if (timeline.scrollX != target) timeline.scrollTo(target, 0)
            return
        }
        // Only non-gesture adjustments use deferred scrolling.
        val token = mediaScrollToken
        val target = (timeline.scrollX + scoreView.gameLeadPixels-oldLead).coerceAtLeast(0)
        timeline.post {
            if (token == mediaScrollToken && !closed && !gameMode && mediaPreview == null) {
                if (scoreMediaPreview != null) followPlayback() else timeline.scrollTo(target,0)
            }
        }
    }
    private fun mediaAskOffset() {
        if (selectionRepeat != null || mediaRangeSelection != null || mediaBusy() || editorMedia == null) return
        val field = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setSingleLine(true); setText(String.format(java.util.Locale.US,"%.3f",mediaOffsetMs/1000.0));setSelectAllOnFocus(true)
        }
        val lock = CheckBox(activity).apply {
            setText(R.string.editor_media_position_lock)
            isChecked = mediaPositionLocked
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            addView(field, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(lock, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(TextView(activity).apply {
                setText(R.string.editor_media_position_lock_help)
                textSize = 12f
                setTextColor(muted)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val popup = AlertDialog.Builder(activity).setTitle(R.string.staff_bgm_offset_title)
            .setMessage(R.string.editor_media_offset_note).setView(content)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok, null).create()
        popup.setOnShowListener {
            popup.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val seconds = field.text.toString().replace(',', '.').toDoubleOrNull()
                if (seconds == null || !seconds.isFinite() || !(seconds * 1000.0).isFinite()) {
                    field.error = activity.getString(R.string.editor_media_position_invalid)
                    return@setOnClickListener
                }
                if (selectionRepeat == null && !mediaBusy() && editorMedia != null) {
                    mediaPositionLocked = lock.isChecked
                    mediaSetOffset((seconds * 1000.0).roundToLong(), numeric = true)
                    mediaUpdateUi()
                }
                popup.dismiss()
            }
        }
        popup.show()
    }
    private fun mediaCancelTask() {
        mediaRequest++
        mediaTask?.interrupt();mediaTask=null
        mediaTaskDialog?.dismiss();mediaTaskDialog=null
        mediaChooserDialog?.dismiss();mediaChooserDialog=null
        if (::mediaTrack.isInitialized && !closed) mediaUpdateUi()
    }
    private fun mediaRemove() {
        if (mediaRangeSelection != null) finishMediaRangeSelection()
        if (scoreMediaPreview != null || selectionRepeat != null) stopPlayback()
        mediaCancelTask();mediaStopPreview()
        editorMedia?.pcm?.delete();editorMedia=null;mediaOffsetMs=0;mediaPositionLocked=false
        if (!closed) mediaUpdateUi()
    }
    private fun mediaChoose() {
        if (mediaBusy()) return
        stopPlayback()
        val request=++mediaRequest
        activity.ensureStaffAudioPermission {
            if (closed || gameMode || request != mediaRequest) return@ensureStaffAudioPermission
            mediaRunTask<List<StaffGameBgmFile>>(R.string.staff_audio_scanning, { _, _ ->
                StaffGameBgmLibrary.scanStaffAudio(activity.applicationContext)
            }) { entries ->
                cleanupMissingEditorMedia(entries)
                val note = activity.getString(R.string.staff_audio_folders) + "\n" +
                    activity.getString(R.string.editor_media_save_note) + "\n" +
                    activity.getString(R.string.staff_editor_cleanup_note)
                if (entries.isEmpty()) {
                    AlertDialog.Builder(activity).setTitle(R.string.editor_media_load)
                        .setMessage(activity.getString(R.string.staff_audio_empty) + "\n\n" + note)
                        .setPositiveButton(android.R.string.ok,null).show()
                    return@mediaRunTask
                }
                val content=LinearLayout(activity).apply {orientation=LinearLayout.VERTICAL;setPadding(dp(12),dp(4),dp(12),0)}
                content.addView(TextView(activity).apply { text=note; textSize=12f; setTextColor(muted) })
                val search=EditText(activity).apply {setSingleLine(true);setHint(R.string.midi_library_search)}
                content.addView(search)
                val list=android.widget.ListView(activity);var visible=entries
                val adapter=android.widget.ArrayAdapter<String>(activity,android.R.layout.simple_list_item_1,
                    entries.map { "${it.name}\n${it.folder}" }.toMutableList())
                list.adapter=adapter;content.addView(list,LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    minOf(dp(380),activity.resources.displayMetrics.heightPixels*48/100)))
                search.addTextChangedListener(object:android.text.TextWatcher {
                    override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int)=Unit
                    override fun afterTextChanged(s:android.text.Editable?)=Unit
                    override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int) {
                        val q=s?.toString()?.trim().orEmpty();visible=entries.filter {it.name.contains(q,true)||it.folder.contains(q,true)}
                        adapter.clear();adapter.addAll(visible.map {"${it.name}\n${it.folder}"});adapter.notifyDataSetChanged()
                    }
                })
                val chooser=AlertDialog.Builder(activity).setTitle(R.string.editor_media_load).setView(content)
                    .setNegativeButton(android.R.string.cancel,null).create()
                mediaChooserDialog=chooser
                chooser.setOnDismissListener { if(mediaChooserDialog===chooser)mediaChooserDialog=null }
                list.setOnItemClickListener { _,_,pos,_ ->
                    val item=visible.getOrNull(pos)?:return@setOnItemClickListener
                    chooser.dismiss();if(!mediaBusy())mediaOpen(item)
                }
                chooser.show()
            }
        }
    }
    /** Modal, cancellable background tasks; a stale result cannot mutate a closed editor. */
    private fun <T> mediaRunTask(title: Int, work: (() -> Unit,(Int)->Unit)->T, apply: (T)->Unit) {
        if (mediaBusy()) return
        val token=++mediaRequest
        val box=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(dp(20),dp(12),dp(20),dp(12)) }
        val bar=android.widget.ProgressBar(activity,null,android.R.attr.progressBarStyleHorizontal).apply {max=100;isIndeterminate=true}
        box.addView(bar,LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,dp(24)))
        val loading=AlertDialog.Builder(activity).setTitle(title).setView(box)
            .setNegativeButton(android.R.string.cancel) { _,_ -> mediaCancelTask() }.create()
        loading.setOnCancelListener {mediaCancelTask()};mediaTaskDialog=loading
        val thread=Thread({
            val check={if(Thread.currentThread().isInterrupted)throw InterruptedException();Unit}
            val result=runCatching {work(check) { p -> handler.post { if(mediaRequest==token&&!closed){bar.isIndeterminate=false;bar.progress=p} } }}
            handler.post {
                if(closed||gameMode||token!=mediaRequest){(result.getOrNull() as? EditorMediaClip)?.pcm?.delete();return@post}
                mediaTask=null;mediaTaskDialog=null;loading.dismiss();mediaUpdateUi()
                result.fold(onSuccess=apply,onFailure={e->Toast.makeText(activity,activity.getString(R.string.editor_media_failed,e.message?:""),Toast.LENGTH_LONG).show()})
            }
        },"editor-media-task")
        mediaTask=thread;loading.show();mediaUpdateUi();thread.start()
    }
    private fun mediaOpen(file: StaffGameBgmFile) {
        val saved = mediaScoreStore.load(file.key)
        if (saved == null || (saved.notes == model.notes() && saved.bpm == editorBpm)) {
            decodeEditorMedia(file, saved, restoreScore = false)
            return
        }
        // Keep both choices readable even on narrow screens.
        val request = mediaRequest
        val choices = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val prompt = AlertDialog.Builder(activity)
            .setTitle(R.string.editor_restore_score_title)
            .setView(android.widget.ScrollView(activity).apply { addView(choices) })
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        choices.addView(TextView(activity).apply {
            text = file.name
            textSize = 14f
            setTextIsSelectable(false)
        })
        fun addChoice(labelId: Int, bpm: Double, replace: Boolean) {
            val action = Button(activity).apply {
                text = activity.getString(labelId, formatScoreBpm(bpm))
                isAllCaps = false
                setSingleLine(false)
                textSize = 15f
                gravity = Gravity.CENTER
                setTextColor(ink)
                backgroundTintList = null
                val shape = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(this@PianoRollEditor.colors.panel)
                    setStroke(dp(1), blue)
                }
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf((blue and 0x00ffffff) or 0x44000000),
                    shape, null)
                setPadding(dp(8), dp(10), dp(8), dp(10))
                minimumHeight = dp(56)
                setOnClickListener {
                    if (mediaChooserDialog === prompt && request == mediaRequest && !mediaBusy()) {
                        prompt.dismiss()
                        decodeEditorMedia(file, saved, restoreScore = replace)
                    }
                }
            }
            choices.addView(action, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) })
        }
        addChoice(R.string.editor_restore_media_only, editorBpm, false)
        addChoice(R.string.editor_restore_score_action, saved.bpm, true)
        mediaChooserDialog = prompt
        prompt.setOnDismissListener {
            if (mediaChooserDialog === prompt) mediaChooserDialog = null
        }
        prompt.show()
    }

    private fun decodeEditorMedia(file: StaffGameBgmFile, saved: EditorMediaSavedScore?, restoreScore: Boolean) {
        stopPlayback();preview.silence()
        mediaRunTask<EditorMediaClip>(R.string.staff_audio_opening,{check,_ -> EditorMediaDecoder.decode(activity.applicationContext,file,check)}) { clip ->
            if (restoreScore && saved != null) remember(snapshot())
            editorMedia?.pcm?.delete()
            editorMedia = clip
            mediaPositionLocked = saved?.positionLocked ?: false
            mediaOffsetMs = saved?.offsetMs ?: 0L
            if (restoreScore && saved != null) {
                model.restoreNotes(saved.notes)
                selected = 0
                updateTempo(saved.bpm)
                refreshScore()
            }
            mediaUpdateUi()
            if (restoreScore) timeline.scrollTo(0, 0)
        }
    }
    private fun startMediaPreview(from: Long) {
        val clip=editorMedia?:return
        if(mediaBusy())return
        mediaStopPreview();stopPlayback();preview.silence()
        val start=from.coerceAtLeast(minOf(0L,mediaOffsetMs))
        if(start>=mediaOffsetMs+clip.durationMs)return
        lateinit var p:EditorMediaPreview
        p=EditorMediaPreview(clip,mediaOffsetMs,editorBpm,start){err->handler.post {
            if(mediaPreview===p){mediaStopPreview();mediaUpdateUi();if(err!=null)errorToast(err)}
        }}
        mediaPreview=p;mediaPlaybackSlot=start*editorBpm/15000.0
        mediaUpdateUi();p.start();scoreView.postOnAnimation(mediaUiStep)
    }
    private fun toggleMediaPreview() {
        if(mediaPreview!=null||mediaResumeAt!=null){mediaStopPreview();mediaUpdateUi();return}
        // Preview from the visible left edge, including negative lead-in if present.
        val slot=(timeline.scrollX-scoreView.gameLeadPixels-scoreView.beatLeft(0)).toDouble()/scoreView.beatWidth
        val ms=(slot*15000.0/editorBpm).roundToLong()
        startMediaPreview(ms.coerceAtLeast(minOf(0L,mediaOffsetMs)))
    }
    private fun repeatSelection(): EditorRepeatSelection {
        val first = aligned(selected)
        return EditorRepeatSelection(first, List(gridSlots) { model.noteAt(first + it) }, editorBpm, mediaOffsetMs)
    }

    private fun updateMediaRepeatButton() {
        if (!::mediaRepeatButton.isInitialized) return
        mediaRepeatButton.isActivated = selectionRepeat != null
        mediaRepeatButton.text = activity.getString(if (mediaRepeatButton.isActivated)
            R.string.editor_media_repeat_stop else R.string.editor_media_repeat_selection)
        mediaRepeatButton.isEnabled = selectionRepeat != null || (editorMedia != null && !mediaBusy())
    }

    private fun updateSelectionRepeat() {
        selectionRepeat?.update(repeatSelection())
    }

    private fun stopSelectionRepeat() {
        val p = selectionRepeat ?: return
        selectionRepeat = null
        p.stop()
        setSelectionRepeatLock(false)
        updateMediaRepeatButton()
    }

    private fun toggleSelectionRepeat() {
        if (selectionRepeat != null) { stopSelectionRepeat(); return }
        val clip = editorMedia ?: return
        if (mediaBusy()) return
        stopPlayback()
        preview.silence()
        lateinit var p: EditorSelectionRepeat
        p = EditorSelectionRepeat(clip, repeatSelection()) { err -> handler.post {
            if (selectionRepeat === p) {
                stopSelectionRepeat()
                if (err != null) errorToast(err)
            }
        } }
        selectionRepeat = p
        setSelectionRepeatLock(true)
        updateMediaRepeatButton()
        p.start()
    }

    private fun mediaRedetect(fromLeft: Boolean) {
        val clip=editorMedia ?: return
        if (mediaBusy()) return
        val first=aligned(selected)
        val slots=gridSlots
        // Only one short PCM window, no full-score pass and no interruption
        // of the running selection repeat. A failed estimate is non-destructive.
        val note = try {
            java.io.RandomAccessFile(clip.pcm,"r").use {
                MediaScoreAnalyzer.redetect(it,editorBpm,slots,first,mediaOffsetMs,mediaThreshold/1000.0,fromLeft)
            }
        } catch (e: Exception) { errorToast(e); return }
        if (note == null) {
            Toast.makeText(activity,R.string.editor_media_redetect_failed,Toast.LENGTH_SHORT).show()
            return
        }
        stopPlayback(keepSelectionRepeat = true)
        val before=model.noteAt(first)
        editOctave=note/12-1
        model.setPitch(first,note%12,editOctave,slots)
        previewIfChanged(before,model.noteAt(first))
        // No auto-advance: compare the changed note at the same cursor.
        syncSelection()
    }

    private fun beginMediaRangeSelection() {
        if (editorMedia == null || mediaBusy() || selectionRepeat != null || mediaRangeSelection != null) return
        stopPlayback()
        preview.silence()
        mediaRangeSelection = EditorMediaDetectionRange(model.size, editingGridSlots)
        mediaNormalActions.visibility = View.GONE
        mediaRangeActions.visibility = View.VISIBLE
        // Preserve previous disabled states. Only the score navigator and the
        // two range controls can be operated during selection.
        val allowed: Set<View> = setOf(scoreView, scoreScrollbar, scrollLeftButton, scrollRightButton,
            mediaRangeConfirm, mediaRangeCancel) + if (mediaPositionLocked) setOf(mediaTrack) else emptySet()
        fun visit(view: View) {
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) visit(view.getChildAt(i))
            } else if (view !in allowed && (view is Button || view is CheckBox || view is SeekBar ||
                    view.isClickable || view.isLongClickable || view === mediaTrack)) {
                mediaRangeDisabledViews[view] = view.isEnabled
                view.isEnabled = false
                view.clearFocus()
            }
        }
        visit(editorSurface)
        dialog.setCancelable(false)
        updateMediaRangeStatus()
    }

    private fun updateMediaRangeStatus() {
        val selection = mediaRangeSelection ?: return
        val range = selection.highlightedSlots()
        mediaRangeStatus.text = when {
            selection.firstTap == null -> activity.getString(R.string.editor_media_range_start)
            !selection.isComplete -> activity.getString(R.string.editor_media_range_end)
            else -> activity.getString(R.string.editor_media_range_count,
                checkNotNull(range).let { (it.last - it.first + 1) / selection.slots })
        }
        mediaRangeConfirm.isEnabled = selection.isComplete
        scoreView.invalidate()
        mediaTrack.invalidate()
    }

    private fun finishMediaRangeSelection() {
        if (mediaRangeSelection == null) return
        mediaRangeSelection = null
        for ((view, enabled) in mediaRangeDisabledViews) view.isEnabled = enabled
        mediaRangeDisabledViews.clear()
        mediaRangeActions.visibility = View.GONE
        mediaNormalActions.visibility = View.VISIBLE
        dialog.setCancelable(true)
        if (!closed) {
            updateUndoButton()
            mediaUpdateUi()
        }
    }

    private fun confirmMediaRangeDetection() {
        val selection = mediaRangeSelection ?: return
        val clip = editorMedia ?: return
        if (!selection.isComplete || mediaBusy()) return
        val range = checkNotNull(selection.highlightedSlots())
        val first = range.first
        val end = range.last + 1
        val bpm = editorBpm
        val offset = mediaOffsetMs
        val threshold = mediaThreshold / 1000.0
        val original = model.notes()
        finishMediaRangeSelection()
        mediaRunTask<MediaScoreAnalyzer.Result>(R.string.editor_media_range_analyzing, { check, progress ->
            java.io.RandomAccessFile(clip.pcm, "r").use {
                MediaScoreAnalyzer.analyzeRange(it, bpm, selection.slots, offset, threshold, first, end, check, progress)
            }
        }) { result ->
            // Do not pad/replace the rest of the score, even if every detected cell is a rest.
            val replacement = selection.replace(original, result.exactNotes())
            editWithUndo {
                model.restoreNotes(replacement)
                selected = first
                scoreView.refresh()
                syncSelection()
                updateScrollbar()
            }
            Toast.makeText(activity, R.string.editor_media_range_done, Toast.LENGTH_SHORT).show()
        }
    }

    private fun mediaGenerate() {
        val clip=editorMedia?:return
        if(mediaBusy())return
        stopPlayback()
        AlertDialog.Builder(activity).setTitle(R.string.editor_media_generate)
            .setMessage(R.string.editor_media_replace).setNegativeButton(android.R.string.cancel,null)
            .setPositiveButton(android.R.string.ok){_,_->
                val bpm=editorBpm;val slots=editingGridSlots;val offset=mediaOffsetMs;val threshold=mediaThreshold/1000.0
                mediaRunTask<MediaScoreAnalyzer.Result>(R.string.editor_media_analyzing,{check,progress->
                    java.io.RandomAccessFile(clip.pcm,"r").use{MediaScoreAnalyzer.analyze(it,bpm,slots,offset,threshold,check,progress)}
                }) { result ->
                    if(result.cells.none{it>=0}) {Toast.makeText(activity,R.string.editor_media_no_notes,Toast.LENGTH_LONG).show();return@mediaRunTask}
                    editWithUndo {model.restoreNotes(result.scoreNotes());selected=0;refreshScore()}
                    timeline.scrollTo(0,0);Toast.makeText(activity,R.string.editor_media_done,Toast.LENGTH_SHORT).show()
                }
            }.show()
    }
    private inner class EditorMediaTrackView(context:Context):View(context) {
        private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
        private var downX = 0f
        private var downOffset = 0L
        private var infoOffset = Long.MIN_VALUE
        private var infoDuration = -1.0
        private var bgmInfo = ""
        private var downScrollX = 0
        private var downLead = 0
        private var headVisible = false
        private var panScore = false
        private var moved = false
        private fun scale()=staffGamePixelsPerMs(scoreView.beatWidth,editorBpm)
        private fun origin()=(timeline.left+scoreView.left+scoreView.gameLeadPixels+scoreView.beatLeft(0)-timeline.scrollX).toDouble()
        override fun onDraw(canvas:Canvas){
            super.onDraw(canvas)
            val live = liveRecording
            val clip = editorMedia
            if (live == null && clip == null) return
            val offsetMs = if (live != null) liveRecordingOffsetMs else mediaOffsetMs
            val durationMs = if (live != null) live.frames / 48.0 else checkNotNull(clip).durationMs.toDouble()
            val peakCount = live?.peakCount() ?: checkNotNull(clip).peaks.size
            canvas.drawColor(colors.panel);val zero=origin();val s=scale();val start=zero+offsetMs*s;val end=start+durationMs*s
            val left=start.coerceIn(0.0,width.toDouble()).toFloat();val right=end.coerceIn(0.0,width.toDouble()).toFloat()
            val top=dp(16).toFloat();val bottom=(height-dp(17)).toFloat();val center=(top+bottom)/2
            if(right>left){
                paint.color=colors.selection;canvas.drawRect(left,0f,right,bottom,paint)
            }
            // Extend the score's idle editing selection into the waveform, using
            // the same aligned slot and scroll origin (not the media offset).
            if(!gameMode && mediaPreview==null && !playbackRunning){
                val column=(selected/gridSlots)*gridSlots
                val range = if (mediaRangeSelection != null) mediaRangeSelection?.highlightedSlots()
                    else column until column + gridSlots
                val selectionLeft=(zero+(range?.first ?: 0)*scoreView.beatWidth).toFloat()
                val selectionRight=(zero+((range?.last ?: -1)+1)*scoreView.beatWidth).toFloat()
                if(range != null && selectionRight>0f && selectionLeft<width.toFloat()){
                    paint.color=colors.selection
                    canvas.drawRect(selectionLeft,0f,selectionRight,bottom,paint)
                    // The clip background already uses selection; add a theme
                    // accent tint so the column remains visible over the clip.
                    paint.color=Color.argb(64,Color.red(blue),Color.green(blue),Color.blue(blue))
                    canvas.drawRect(selectionLeft,0f,selectionRight,bottom,paint)
                }
            }
            // The media-only tail remains scrollable for alignment, without drawing
            // fictitious editable bars above it. Keep beat guides on the waveform.
            if (live == null && s > 0.0 && right > left) {
                val step = gridSlots
                val slotWidth = scoreView.beatWidth
                val first = maxOf(model.size, kotlin.math.ceil((left - zero) / slotWidth).toInt())
                val last = minOf(mediaDisplaySlots(), kotlin.math.floor((right - zero) / slotWidth).toInt())
                val firstAligned = ((first + step - 1) / step) * step
                paint.strokeWidth = 1f
                for (slot in firstAligned..last step step) {
                    val x = (zero + slot * slotWidth).toFloat()
                    paint.color = Color.argb(if (slot % ScoreParser.SLOTS_PER_BAR == 0) 96 else 38,
                        Color.red(ink), Color.green(ink), Color.blue(ink))
                    canvas.drawLine(x, 0f, x, bottom, paint)
                }
            }
            if(right>left){
                for(x in left.toInt() until right.toInt()){
                    val from=kotlin.math.floor((x-start)/s/20).toInt().coerceIn(0,peakCount)
                    val to=kotlin.math.ceil((x+1-start)/s/20).toInt().coerceIn(from,peakCount)
                    val limit = maxOf(to, minOf(from + 1, peakCount))
                    var peak=0f
                    if (live != null) peak = live.peakBetween(from, limit)
                    else { val peaks = checkNotNull(clip).peaks; for(i in from until limit) peak=maxOf(peak,peaks[i]) }
                    val h=peak*(bottom-top)/2;paint.color=if(x<zero)muted else blue;paint.strokeWidth=1f
                    canvas.drawLine(x.toFloat(),center-h,x.toFloat(),center+h,paint)
                }
                val save=canvas.save();canvas.clipRect(left,0f,right,bottom);paint.color=ink;paint.textSize=dp(12).toFloat()
                canvas.drawText(if (live != null) activity.getString(R.string.editor_recorded_audio) else checkNotNull(clip).file.name,left+dp(4),dp(13).toFloat(),paint);canvas.restoreToCount(save)
            }
            paint.color=ink;paint.strokeWidth=dp(1).toFloat();if(zero in 0.0..width.toDouble())canvas.drawLine(zero.toFloat(),0f,zero.toFloat(),bottom,paint)
            val cursorSlot = if (mediaPreview != null) mediaPlaybackSlot else if (scoreMediaPreview != null) playbackSlot else null
            if(cursorSlot!=null){val x=zero+cursorSlot*scoreView.beatWidth;paint.color=blue;paint.strokeWidth=dp(2).toFloat();canvas.drawLine(x.toFloat(),0f,x.toFloat(),bottom,paint)}
            val info = if (live != null) activity.getString(R.string.editor_media_position, offsetMs)
            else {
                if (infoOffset != offsetMs || infoDuration != durationMs) {
                    infoOffset = offsetMs
                    infoDuration = durationMs
                    bgmInfo = activity.getString(R.string.staff_bgm_track_info, offsetMs / 1000.0, durationMs / 1000.0)
                }
                bgmInfo
            }
            paint.color = muted
            paint.textSize = dp(11).toFloat()
            canvas.drawText(info, dp(4).toFloat(), height - dp(4).toFloat(), paint)
        }
        override fun performClick(): Boolean { super.performClick(); mediaAskOffset(); return true }
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val blocked = !isEnabled || selectionRepeat != null || mediaBusy() || editorMedia == null ||
                (mediaRangeSelection != null && !mediaPositionLocked)
            if (blocked) {
                if (mediaDragging) finishWaveGesture()
                return false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downOffset = mediaOffsetMs
                    mediaScrollToken++
                    downScrollX = timeline.scrollX
                    downLead = scoreView.gameLeadPixels
                    headVisible = origin() + downOffset * scale() >= -1.0
                    panScore = mediaPositionLocked
                    moved = false
                    mediaDragging = true
                    handler.removeCallbacks(mediaResumeStep)
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (event.pointerCount == 1) {
                        val dx = event.rawX - downX
                        if (abs(dx) >= dp(3)) moved = true
                        if (moved) {
                            if (panScore) {
                                // Scroll the common score/waveform time axis, not the clip offset.
                                // Pause only automatic viewport following during the gesture.
                                mediaPanningScore = true
                                val limit = (scoreView.scoreRight() - timeline.width).coerceAtLeast(0)
                                timeline.scrollTo((downScrollX - dx.roundToInt()).coerceIn(0, limit), 0)
                            } else if (!mediaPositionLocked && mediaRangeSelection == null) {
                                mediaPanningScore = true
                                mediaSetOffset(downOffset + (dx / scale()).roundToLong(),
                                    dragScroll = downScrollX, dragLead = downLead, headVisible = headVisible)
                            }
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    finishWaveGesture()
                    if (!moved && mediaRangeSelection == null) performClick()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    finishWaveGesture()
                    return true
                }
            }
            return true
        }
        private fun finishWaveGesture() {
            mediaDragging = false
            mediaPanningScore = false
            if (mediaResumeAt != null) handler.postDelayed(mediaResumeStep, 220L)
            parent?.requestDisallowInterceptTouchEvent(false)
        }
    }

    private fun toggleGamePlay(recordInput: Boolean) {
        if (gameRunning) { stopGamePlay(); return }
        if (closed || !gameMode || gameCapture != null || recorder != null || countInActive ||
            gameRouteWarningDialog != null) return
        if (gameBgm?.audioMissing == true) {
            Toast.makeText(activity, R.string.training_audio_missing, Toast.LENGTH_LONG).show()
            return
        }
        if (!syncTrainingOutput()) return
        // Save the score as soon as Play is pressed, even if the user then
        // cancels the output warning or microphone permission request.
        if (!saveCurrentGameBgm()) return
        if (gameEchoCheck.isChecked) {
            startGamePlay(recordInput)
            return
        }
        if (RecordingOutputRoute.hasWirelessMediaOutput(activity)) {
            showGameRouteWarning(recordInput, R.string.editor_record_wireless_title,
                R.string.staff_game_wireless_message, R.string.staff_game_wireless_start)
        } else if ((gameBgm?.audioFile != null || gameBgm?.file?.hasAudio == true) && !StaffGameBgmLibrary.hasExternalOutput(activity)) {
            showGameRouteWarning(recordInput, R.string.staff_bgm_route_title,
                R.string.staff_bgm_route_message, R.string.staff_bgm_continue)
        } else startGamePlay(recordInput)
    }

    private fun showGameRouteWarning(recordInput: Boolean, title: Int, message: Int, positive: Int) {
        val warning = AlertDialog.Builder(activity).setTitle(title).setMessage(message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(positive) { _, _ ->
                if (!closed && gameMode) startGamePlay(recordInput)
            }.create()
        gameRouteWarningDialog = warning
        warning.setOnDismissListener {
            if (gameRouteWarningDialog === warning) gameRouteWarningDialog = null
        }
        warning.show()
    }

    private fun startGamePlay(recordInput: Boolean) {
        if (gameRunning) { stopGamePlay(); return }
        if (closed || !gameMode || gameCapture != null || recorder != null || countInActive ||
            gameRangeDialog != null) return
        val token = ++gameStartToken
        // Closing the table releases its AudioRecord on the worker. Do not open a
        // second microphone until that release finishes, even for an immediate Play.
        if (gameRangeMonitor != null) {
            gameRangeMonitor?.stop()
            gameRangeResume = {
                gameRangeResume = null
                if (!closed && token == gameStartToken) startGamePlay(recordInput)
            }
            return
        }
        activity.ensureEditorMicrophonePermission {
            if (closed || !gameMode || token != gameStartToken || gameCapture != null ||
                recorder != null || countInActive || scoreViewport.width <= 0) return@ensureEditorMicrophonePermission
            if (trainingOutput.current() != positionOutput &&
                (!syncTrainingOutput() || !saveCurrentGameBgm())) return@ensureEditorMicrophonePermission
            prepareKey(token) { shifted ->
                if (!closed && gameMode && token==gameStartToken && gameCapture==null &&
                    syncTrainingOutput()) beginTraining(recordInput,shifted)
            }
        }
    }

    private fun beginTraining(recordInput: Boolean, shifted: java.io.File?) {
        preview.silence()
        timeline.scrollTo(0, 0)
        gameTrace.clear()
        gameHitEffects.clear()
        val scoreTargets = DoubleArray(model.size) { targetHz(it) ?: 0.0 }
        val scoredSlots = scoreTargets.count { it > 0.0 }
        gameMatchedSlots = 0.0
        clearGameResult()
        // One immutable placement for the renderer, score clock and player.
        val playbackBgm = gameBgm?.let { if (shifted == null) it else TrainingKeyCache.playback(it,shifted) }
        val timing = StaffGameTiming(editorBpm, model.size, gameCountInBeats, gameTolerancePercent,
            bgmOffsetMs = playbackBgm?.firstStartMs ?: 0L)
        gameTiming = timing
        gameDisplayedSeconds = 0.0
        gameBgaView.updateFrameReady(false)
        val wantsVideo = playbackBgm?.let { it.file.isVideo && it.bgaTransparency < 100 } == true
        val surface = if (wantsVideo) gameBgaView.acquireSurface() else null
        if (wantsVideo && surface == null) Toast.makeText(activity,
            R.string.staff_bga_audio_fallback, Toast.LENGTH_LONG).show()
        val preparedVideo = gameBgaView.takeVideo(if (surface != null) playbackBgm?.file else null)
        lateinit var capture: StaffGamePitchCapture
        val app = activity.applicationContext
        capture = StaffGamePitchCapture(app, editorBpm, timing,
            recording = if (!recordInput) null else TrainingRecording(app) { name ->
                handler.post {
                    val message = if (name == null) app.getString(R.string.range_record_error)
                        else "✓ Download/UtaMaru/$name.wav"
                    Toast.makeText(app, message, Toast.LENGTH_LONG).show()
                }
            },
            scoreTargets = scoreTargets,
            onPitch = { from, to, hz ->
                handler.post {
                    if (!closed && gameRunning && gameCapture === capture)
                        appendGamePitch(timing, from, to, hz)
                }
            },
            onDone = { error ->
                handler.post {
                    if (gameCapture === capture) {
                        // Only a naturally completed play produces a result.
                        // All pitch callbacks precede this callback on the UI handler.
                        if (!closed && gameRunning && error == null && scoredSlots > 0) {
                            val percent = (100.0 * gameMatchedSlots / scoredSlots).coerceIn(0.0, 100.0)
                            animateGameResult(percent)
                        } else {
                            clearGameResult()
                        }
                        gameCapture = null
                        resetGameView()
                        syncTrainingOutput()
                        if (returnToEditingAfterGameStop) {
                            returnToEditingAfterGameStop = false
                            if (!closed && gameMode) toggleGameMode()
                        }
                        if (!closed && error != null) Toast.makeText(activity,
                            activity.getString(R.string.staff_game_capture_error) + " (" + error + ")",
                            Toast.LENGTH_LONG).show()
                    }
                }
            }, bgm = playbackBgm, noiseThresholdPercent = gameNoiseThresholdPercent,
            useEchoCanceler = gameEchoCheck.isChecked,
            onEchoUnavailable = { handler.post {
                if (!closed && gameCapture === capture) {
                    Toast.makeText(activity, trainingLabel(
                        "回り込み抑制を有効にできないため、通常のマイク入力で続けます。",
                        "Echo cancellation unavailable. Continuing with normal microphone input.",
                        "無法啟用回音抑制，將繼續使用一般麥克風輸入。"), Toast.LENGTH_LONG).show()
                }
            } },
            bgaSurface = surface, preparedVideo = preparedVideo,
            onVideoFrame = { ready -> handler.post {
                if (!closed && gameRunning && gameCapture === capture) gameBgaView.updateFrameReady(ready)
            } },
            onVideoSize = { w, h -> handler.post {
                if (!closed && gameRunning && gameCapture === capture) gameBgaView.updateUnknownSize(w, h)
            } },
            onVideoFallback = { handler.post {
                if (!closed && gameRunning && gameCapture === capture) {
                    gameBgaView.updateFrameReady(false)
                    Toast.makeText(activity, R.string.staff_bga_audio_fallback, Toast.LENGTH_LONG).show()
                }
            } })
        gameRecording = recordInput
        gameCapture = capture
        gameRunning = true
        setGamePlaybackUi()
        scoreViewport.invalidate()
        scoreViewport.postOnAnimation(gameUiStep)
        try { capture.start() } catch (e: Exception) {
            preparedVideo?.discard()
            surface?.release()
            gameCapture = null
            clearGameResult()
            resetGameView()
            errorToast(e)
        }
    }

    private fun resetGameView() {
        gameRunning = false
        if (::gameBgaView.isInitialized) gameBgaView.updateFrameReady(false)
        gameHitEffects.clear()
        gameTiming = null
        if (::scoreViewport.isInitialized) {
            scoreViewport.removeCallbacks(gameUiStep)
            scoreViewport.invalidate()
        }
        if (closed) return
        timeline.scrollTo(0, 0)
        scoreView.invalidate()
        setGamePlaybackUi()
    }

    private fun stopGamePlay() {
        gameRouteWarningDialog?.dismiss()
        gameRouteWarningDialog = null
        gameStartToken++
        cancelKeyPreparation()
        if (gameCapture == null && !gameRunning) return
        gameCapture?.stop()
        clearGameResult()
        resetGameView()
    }
    private fun aligned(step: Int) = (step.coerceIn(0, model.size - 1) / gridSlots) * gridSlots
    // In button-entry mode, pitch keys write the current beat and optionally
    // advance. The octave keys only choose the pitch register for future input.
    private var autoAdvanceNotes = activity.getSharedPreferences("utamaru_editor_settings", Context.MODE_PRIVATE)
        .getBoolean("auto_advance_notes", true)
    private var editOctave = source.firstOrNull { it.frequency != null }
        ?.label?.lastOrNull()?.digitToIntOrNull()?.coerceIn(1, 6) ?: 4
    private lateinit var scoreView: StaffScoreView
    private lateinit var timeline: HorizontalScrollView
    private lateinit var octaveInfo: TextView
    private lateinit var scoreScrollbar: android.widget.SeekBar
    private lateinit var editorScrolling: ScrollView
    private lateinit var pinnedScore: LinearLayout
    private var landscapeMode = false
    private lateinit var scrollStatus: TextView
    private lateinit var scrollLeftButton: Button
    private lateinit var scrollRightButton: Button
    private lateinit var dialog: Dialog
    private lateinit var playFromStartButton: Button
    private lateinit var playFromCurrentButton: Button
    private var playingFromStart: Boolean? = null
    private val handler = Handler(Looper.getMainLooper())
    private var playbackRunning = false
    private var playbackSlot = -1.0
    // Read the AudioTrack head on the display frame, just like media preview.
    // Avoid the audio worker's block-rate position updates and timestamp clamp.
    // Do not extrapolate beyond the reported playback head.
    private val playbackUiStep = object : Runnable {
        override fun run() {
            if (!playbackRunning || closed) return
            val position = scoreMediaPreview?.position() ?: preview.currentEditorScorePosition()
            if (position != playbackSlot) {
                val oldX = scoreView.playheadX(playbackSlot)
                playbackSlot = position
                selected = aligned(position.toInt())
                if (scoreView.playheadX(position) != oldX) followPlayback()
            }
            scoreView.postOnAnimation(this)
        }
    }

    private fun updatePlaybackButtons() {
        if (::playFromStartButton.isInitialized) {
            playFromStartButton.isActivated = playbackRunning && playingFromStart == true
            playFromStartButton.text = if (playFromStartButton.isActivated)
                "■ 再生停止" else "▶最初から再生"
        }
        if (::playFromCurrentButton.isInitialized) {
            playFromCurrentButton.isActivated = playbackRunning && playingFromStart == false
            playFromCurrentButton.text = if (playFromCurrentButton.isActivated)
                "■ 再生停止" else "▶選択位置から再生"
        }
    }

    private fun stopPlayback(keepSelectionRepeat: Boolean = false) {
        if (!keepSelectionRepeat) stopSelectionRepeat()
        mediaStopPreview()
        val combined = scoreMediaPreview
        scoreMediaPreview = null
        combined?.stop()
        if (::mediaTrack.isInitialized && combined != null) mediaTrack.invalidate()
        if (!playbackRunning) return
        playbackRunning = false
        playbackSlot = -1.0
        selected = aligned(selected)
        if (::scoreView.isInitialized) scoreView.invalidate()
        playingFromStart = null
        scoreView.removeCallbacks(playbackUiStep)
        preview.stopScore()
        updatePlaybackButtons()
    }

    private fun togglePlayback(fromStart: Boolean) {
        // The active button stops playback. The other button changes the start point.
        if (playbackRunning && playingFromStart == fromStart) {
            stopPlayback()
            return
        }
        stopPlayback()
        if (closed || countInActive || recorder != null || mediaTask != null) return
        val startBeat = if (fromStart) 0 else selected
        selected = startBeat
        playbackRunning = true
        playingFromStart = fromStart
        playbackSlot = startBeat.toDouble()
        syncSelection()
        followPlayback()
        updatePlaybackButtons()
        // Establish the start bar and viewport before submitting score audio.
        val clip = editorMedia
        if (clip != null && !gameMode) {
            preview.silence()
            lateinit var combined: EditorScoreMediaPreview
            combined = EditorScoreMediaPreview(clip, mediaOffsetMs, model.notes(), editorBpm, startBeat) { error ->
                handler.post {
                    if (scoreMediaPreview === combined) {
                        stopPlayback()
                        if (error != null) errorToast(error)
                    }
                }
            }
            scoreMediaPreview = combined
            combined.start()
        } else {
            preview.startScore(model.notes(), editorBpm, startBeat)
        }
        scoreView.postOnAnimation(playbackUiStep)
    }
    private val colors = UiTheme.palette(activity)
    private val ink = colors.ink
    private val muted = colors.muted
    private val blue = colors.accent
    private val pitchNames = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density + 0.5f).toInt()
    private fun label(value: String, size: Float, color: Int = ink): TextView =
        LocalizedTextView(activity).apply { text = value; textSize = size; setTextColor(color) }
    // Keep the normal and disabled colors explicit, as on the score preset buttons.
    private fun transportButton(value: String, action: () -> Unit) = button(value, action).apply {
        val dark = UiTheme.isDark(activity)
        val states = arrayOf(intArrayOf(android.R.attr.state_activated),
            intArrayOf(-android.R.attr.state_enabled), intArrayOf())
        backgroundTintList = ColorStateList(states, intArrayOf(
            Color.parseColor("#FF9800"),
            Color.parseColor(if (dark) "#34363B" else "#EEEEEE"),
            Color.parseColor(if (dark) "#5A595B" else "#D6D7D7")
        ))
        setTextColor(ColorStateList(states, intArrayOf(
            Color.parseColor("#241506"),
            Color.parseColor(if (dark) "#AEB0B4" else "#656565"),
            if (dark) Color.WHITE else Color.parseColor("#212121")
        )))
    }

    private fun styleNavigationButton(button: Button) = with(button) {
        val dark = UiTheme.isDark(activity)
        val states = arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf())
        backgroundTintList = ColorStateList(states, intArrayOf(
            Color.parseColor(if (dark) "#4E405F" else "#C5B7DA"),
            Color.parseColor(if (dark) "#8052C4" else "#7043B5")
        ))
        setTextColor(ColorStateList(states, intArrayOf(
            Color.parseColor(if (dark) "#C8BDD8" else "#46375D"), Color.WHITE
        )))
    }

    private fun button(value: String, f: () -> Unit) = LocalizedButton(activity).apply {
        text = value; isAllCaps = false; setOnClickListener {
            if (mediaRangeSelection != null && this !== mediaRangeConfirm && this !== mediaRangeCancel) return@setOnClickListener
            if (selectionRepeat == null || this === mediaRepeatButton || this in repeatEditButtons) f()
        }
        editButtons.add(this)
    }
    private fun repeatEditButton(value: String, f: () -> Unit): Button =
        button(value, f).also { repeatEditButtons.add(it) }
    // Keep insertion/deletion labels on exactly two lines, scaling text down on small screens.
    private fun twoLineButton(value: String, f: () -> Unit): Button = button(value, f).apply {
        gravity = Gravity.CENTER
        setPadding(dp(2), 0, dp(2), 0)
        maxLines = 2
        setAutoSizeTextTypeUniformWithConfiguration(
            9, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP
        )
    }
    private fun row(vararg buttons: Button, height: Int = 40) = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        for (b in buttons) addView(b, LinearLayout.LayoutParams(0, dp(height), 1f))
    }
    private fun append(parent: LinearLayout, view: View, margin: Int = 0) {
        parent.addView(view, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(margin) })
    }

    /** The judgment bar belongs to the viewport, not the scrollable staff. */
    private inner class GameScoreViewport(context: Context) : FrameLayout(context) {
        private val barPaint = Paint().apply { color = blue }
        private val hitPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val hitDensity = resources.displayMetrics.density
        private val hitRingColor = Color.rgb(0, 185, 135)
        private val hitParticleColor = Color.rgb(45, 205, 140)
        // Three directions per burst; alternate to keep consecutive hits varied.
        private val hitDx = floatArrayOf(0f, 0.866f, -0.866f, 0.5f, 0.5f, -1f)
        private val hitDy = floatArrayOf(-1f, 0.5f, 0.5f, -0.866f, 0.866f, 0f)

        private fun drawHitEffects(canvas: Canvas) {
            val now = SystemClock.uptimeMillis()
            val x = barCenterX().toFloat()
            for (burst in gameHitEffects.bursts) {
                if (burst.startedMs < 0L) continue
                val age = now - burst.startedMs
                if (age < 0L || age >= StaffGameHitEffects.LIFE_MS) continue
                // Two delayed wavefronts with soft shoulders and a bright crest.
                // Simple translucent strokes: no blur, bitmap or shader allocation.
                val y = scoreView.gamePitchViewportY(burst.hz)
                hitPaint.style = Paint.Style.STROKE
                for (wave in 0..1) {
                    val phase = (age - wave * StaffGameHitEffects.WAVE_DELAY_MS).toFloat() /
                        StaffGameHitEffects.WAVE_LIFE_MS
                    if (phase < 0f || phase >= 1f) continue
                    val fade = 1f - phase
                    val rise = (phase * 12f).coerceAtMost(1f)
                    val opacity = fade * rise * (if (wave == 0) 1f else 0.72f)
                    val radius = (3f + 27f * phase) * hitDensity
                    hitPaint.color = hitRingColor
                    hitPaint.strokeWidth = (7f - 3f * phase) * hitDensity
                    hitPaint.alpha = (30f * opacity).toInt()
                    canvas.drawCircle(x, y, radius, hitPaint)
                    hitPaint.strokeWidth = (4f - 1.5f * phase) * hitDensity
                    hitPaint.alpha = (72f * opacity).toInt()
                    canvas.drawCircle(x, y, radius, hitPaint)
                    hitPaint.strokeWidth = (1.5f - 0.7f * phase) * hitDensity
                    hitPaint.alpha = (200f * opacity).toInt()
                    canvas.drawCircle(x, y, radius, hitPaint)
                }

                val particleAge = age.toFloat() / 280f
                if (particleAge >= 1f) continue
                val particleFade = 1f - particleAge
                val distance = (4f + 17f * particleAge) * hitDensity
                val radius = (1f + 0.7f * particleFade) * hitDensity
                val first = if (burst.alternate) 3 else 0
                hitPaint.style = Paint.Style.FILL
                for (i in first until first + 3) {
                    val px = x + hitDx[i] * distance
                    val py = y + hitDy[i] * distance
                    hitPaint.color = hitParticleColor
                    hitPaint.alpha = (230f * particleFade).toInt()
                    canvas.drawCircle(px, py, radius, hitPaint)
                    hitPaint.color = Color.WHITE
                    hitPaint.alpha = (220f * particleFade).toInt()
                    canvas.drawCircle(px, py, radius * 0.48f, hitPaint)
                }
            }
        }
        private val frequencyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            typeface = Typeface.DEFAULT_BOLD
            textSize = (12f * resources.displayMetrics.scaledDensity).coerceAtMost(dp(16).toFloat())
            textAlign = Paint.Align.CENTER
        }
        private val frequencyBackground = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = colors.staffBackground
        }
        private var cachedFrequencyHz: Double? = null
        private var cachedFrequencyText = "— Hz"
        private val barWidth = 3f // Physical pixels, matching the playback bar.
        private val travel: Float get() = (width.toFloat() - barWidth).coerceAtLeast(0f)
        private var dragging = false

        fun barCenterX(): Double = (gameBarFraction * travel).roundToInt() + barWidth / 2.0

        private fun moveBar(x: Float) {
            if (gameCapture != null || travel <= 0f) return
            gameBarFraction = ((x - barWidth / 2f) / travel).coerceIn(0f, 1f)
            invalidate()
            if (::gameBgmTrack.isInitialized) invalidateTrainingTracks()
        }

        private fun saveBarPosition() {
            editorSettings.edit().putFloat("game_bar_fraction", gameBarFraction).apply()
        }

        /** Look up an already captured, half-open pitch interval at the bar's score coordinate. */
        private fun pitchSpanAtSlot(slot: Double): StaffGamePitchSpan? {
            var lo = 0
            var hi = gameTrace.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (gameTrace[mid].endSlot <= slot) lo = mid + 1 else hi = mid
            }
            val span = gameTrace.getOrNull(lo) ?: return null
            return if (slot >= span.startSlot && slot < span.endSlot) span else null
        }

        private fun drawFrequencyAtBar(canvas: Canvas) {
            // Review only: the stored trace already contains the original Hz values.
            // No extra microphone samples, pitch calculations or per-frame recording.
            if (gameCapture != null || gameRunning ||
                (gameTrace.isEmpty() && gameResultLabel.text.isEmpty())) return
            val slot = (barCenterX() - timeline.left - scoreView.left + timeline.scrollX -
                scoreView.gameLeadPixels - scoreView.beatLeft(0)) / scoreView.beatWidth
            val span = pitchSpanAtSlot(slot)
            val hz = span?.hz
            // Use the recorded judgment even when adjacent spans have identical Hz.
            frequencyPaint.color = if (span?.matchesTarget == true) Color.rgb(0, 200, 83) else ink
            if (hz != cachedFrequencyHz) {
                cachedFrequencyHz = hz
                cachedFrequencyText = if (hz == null) "— Hz" else
                    String.format(java.util.Locale.US, "%.3f Hz", hz)
            }
            val halfWidth = frequencyPaint.measureText(cachedFrequencyText) / 2f + dp(3)
            val center = if (width >= halfWidth * 2f)
                barCenterX().toFloat().coerceIn(halfWidth, width - halfWidth) else width / 2f
            val baseline = dp(1) - frequencyPaint.ascent()
            val bottom = baseline + frequencyPaint.descent() + dp(1)
            canvas.drawRoundRect(center - halfWidth, 0f, center + halfWidth, bottom,
                dp(2).toFloat(), dp(2).toFloat(), frequencyBackground)
            canvas.drawText(cachedFrequencyText, center, baseline, frequencyPaint)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            if (::gameBgaView.isInitialized && gameBgaView.visibility == View.VISIBLE) {
                gameBgaView.measure(MeasureSpec.makeMeasureSpec(measuredWidth, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(measuredHeight, MeasureSpec.EXACTLY))
            }
        }

        override fun dispatchDraw(canvas: Canvas) {
            val timing = gameTiming
            val capture = gameCapture
            if (gameRunning && timing != null && capture != null) {
                // Short microphone reads may change the estimated clock by a fraction of
                // a frame. Never move the displayed score backwards during a run.
                gameDisplayedSeconds = maxOf(gameDisplayedSeconds, capture.elapsedSeconds()).coerceAtMost(timing.endSeconds)
                val translation = timing.translationAt(gameDisplayedSeconds, barCenterX(),
                    scoreView.beatLeft(0).toDouble(), scoreView.beatWidth)
                // A virtual, signed scroll position permits the lead-in and tail to pass
                // the fixed bar without HorizontalScrollView clamping either edge.
                val save = canvas.save()
                canvas.clipRect(0f, 0f, width.toFloat(), height.toFloat())
                // Draw the fixed video layer, not the horizontally scrolling staff child.
                val bgaVisible = gameBgaView.visibility == View.VISIBLE
                if (bgaVisible) drawChild(canvas, gameBgaView, drawingTime)
                scoreView.drawGameFrame(canvas, translation.toFloat(),
                    transparentBackground = bgaVisible && gameBgaView.frameReady)
                canvas.restoreToCount(save)
            } else {
                super.dispatchDraw(canvas)
            }
            if (!gameMode || !::scoreView.isInitialized || width <= 0 || height <= 0) return
            // Overlay in viewport coordinates, AFTER the scrollable child is drawn.
            // Moving the score (including by its navigator) never moves this bar.
            val left = (gameBarFraction * travel).roundToInt().toFloat()
            val save = canvas.save()
            canvas.clipRect(0f, 0f, width.toFloat(), height.toFloat())
            canvas.drawRect(left, scoreView.judgmentBarTop(), left + barWidth,
                scoreView.judgmentBarBottom(), barPaint)
            if (gameRunning && timing != null && capture != null) drawHitEffects(canvas)
            drawFrequencyAtBar(canvas)
            canvas.restoreToCount(save)
        }

        override fun onInterceptTouchEvent(event: MotionEvent): Boolean =
            if (gameMode) true else super.onInterceptTouchEvent(event)

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!gameMode) return super.onTouchEvent(event)
            if (gameCapture != null) return true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    moveBar(event.x)
                }
                MotionEvent.ACTION_MOVE -> if (dragging && event.pointerCount == 1) moveBar(event.x)
                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        if (event.pointerCount == 1) moveBar(event.x)
                        saveBarPosition()
                    }
                    dragging = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    performClick()
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (dragging) saveBarPosition()
                    dragging = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            return true
        }

        override fun performClick(): Boolean { super.performClick(); return true }
    }

    /**
     * Broaden hit testing without changing the SeekBar's measured height, position or drawing.
     * The surface receives DOWN before its child ScrollView / score panel. Forward only taps
     * OUTSIDE the original SeekBar bounds; normal touches keep Android's native handling.
     */
    private inner class ExpandedSliderTouchSurface(context: Context) : LinearLayout(context) {
        private val sliders = mutableListOf<Pair<SeekBar, Boolean>>()
        private var forwardedSlider: SeekBar? = null

        // The display stays unchanged. Catch horizontal drags from the entire region
        // immediately below the toolbar down to the bottom of the staff viewport,
        // including the narrow inset around the staff's actual child view.
        private var scoreSwipeTop: View? = null
        private var scoreSwipeViewport: HorizontalScrollView? = null
        private var scoreSwipeCandidate = false
        private var scoreSwipeActive = false
        private var scoreSwipeDownX = 0f
        private var scoreSwipeDownY = 0f
        private var scoreSwipeLastX = 0f

        fun registerScoreSwipeRegion(top: View, viewport: HorizontalScrollView) {
            scoreSwipeTop = top
            scoreSwipeViewport = viewport
        }

        // The score navigator alone uses an expanded hit zone.
        fun registerSlider(slider: SeekBar, allowAbove: Boolean) {
            sliders.add(slider to allowAbove)
        }

        private fun beginScoreSwipeIfInside(event: MotionEvent) {
            scoreSwipeCandidate = false
            scoreSwipeActive = false
            // In game mode all direct staff touches belong to the judgment bar.
            if (gameMode) return
            val top = scoreSwipeTop ?: return
            val viewport = scoreSwipeViewport ?: return
            if (!viewport.isEnabled) return
            val topBounds = Rect()
            val scoreBounds = Rect()
            val surfaceBounds = Rect()
            if (!top.getGlobalVisibleRect(topBounds) ||
                !viewport.getGlobalVisibleRect(scoreBounds) ||
                !getGlobalVisibleRect(surfaceBounds)) return
            // The start edge is exactly under the toolbar; the lower edge is the
            // score viewport, not the navigator's label or its SeekBar.
            val swipeBounds = Rect(surfaceBounds.left, topBounds.top,
                surfaceBounds.right, scoreBounds.bottom)
            if (!swipeBounds.contains(event.rawX.toInt(), event.rawY.toInt())) return
            scoreSwipeCandidate = true
            scoreSwipeDownX = event.rawX
            scoreSwipeDownY = event.rawY
            scoreSwipeLastX = event.rawX
        }

        private var repeatTouchTarget: View? = null
        private var repeatControlsGesture = false

        private fun dispatchRepeatTouch(event: MotionEvent): Boolean {
            val surfacePosition = IntArray(2)
            getLocationOnScreen(surfacePosition)
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                fun contains(target: View): Boolean {
                    val visible = Rect()
                    val position = IntArray(2)
                    target.getLocationOnScreen(position)
                    return target.isEnabled && target.isShown && target.getLocalVisibleRect(visible) &&
                        visible.contains((surfacePosition[0] + event.x - position[0]).toInt(),
                            (surfacePosition[1] + event.y - position[1]).toInt())
                }
                // Allow vertical navigation to the pitch/rest buttons in the lower
                // controls panel. All non-edit controls there are disabled.
                repeatControlsGesture = contains(editorScrolling)
                // In the pinned region only repeat/edit views receive touches.
                // Bypass the score's horizontal scrolling and expanded slider hit zones.
                repeatTouchTarget = if (repeatControlsGesture) null else
                    listOf(mediaRepeatButton, mediaRedetectLeftButton, mediaRedetectRightButton, scoreView).firstOrNull { contains(it) }
            }
            if (repeatControlsGesture) {
                super.dispatchTouchEvent(event)
                if (event.actionMasked == MotionEvent.ACTION_UP ||
                    event.actionMasked == MotionEvent.ACTION_CANCEL) repeatControlsGesture = false
                return true
            }
            repeatTouchTarget?.let { target ->
                val position = IntArray(2)
                target.getLocationOnScreen(position)
                val shifted = MotionEvent.obtain(event)
                shifted.offsetLocation((surfacePosition[0] - position[0]).toFloat(),
                    (surfacePosition[1] - position[1]).toFloat())
                target.dispatchTouchEvent(shifted)
                shifted.recycle()
            }
            if (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL) repeatTouchTarget = null
            return true // All other touches are consumed, not forwarded.
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (selectionRepeat != null) return dispatchRepeatTouch(event)
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                repeatTouchTarget = null
                repeatControlsGesture = false
                forwardedSlider = null
                beginScoreSwipeIfInside(event)
                val surfacePosition = IntArray(2)
                getLocationOnScreen(surfacePosition)
                val touchX = (surfacePosition[0] + event.x).toInt()
                val touchY = (surfacePosition[1] + event.y).toInt()
                val insideGameStaff = gameMode && ::scoreViewport.isInitialized &&
                    IntArray(2).let { position ->
                        scoreViewport.getLocationOnScreen(position)
                        touchX >= position[0] && touchX < position[0] + scoreViewport.width &&
                            touchY >= position[1] && touchY < position[1] + scoreViewport.height
                    }
                for ((slider, allowAbove) in sliders) {
                    if (insideGameStaff) break
                    if (!slider.isEnabled || slider.visibility != View.VISIBLE ||
                        slider.width <= 0 || slider.height <= 0) continue
                    val visible = Rect()
                    if (!slider.getGlobalVisibleRect(visible)) continue
                    val sliderPosition = IntArray(2)
                    slider.getLocationOnScreen(sliderPosition)
                    val extraHeight = (dp(48) - slider.height).coerceAtLeast(0)
                    val upper = if (allowAbove) extraHeight / 2 else 0
                    val lower = extraHeight - upper
                    val hit = Rect(sliderPosition[0], sliderPosition[1] - upper,
                        sliderPosition[0] + slider.width,
                        sliderPosition[1] + slider.height + lower)
                    val withinHit = hit.contains(touchX, touchY)
                    val withinOriginal = visible.contains(touchX, touchY)
                    if (withinHit && !withinOriginal) {
                        forwardedSlider = slider
                        break
                    }
                }
            }
            val slider = forwardedSlider
            if (slider != null) {
                // Surface and SeekBar can be in different branches of the view hierarchy.
                val parentPosition = IntArray(2)
                val sliderPosition = IntArray(2)
                getLocationOnScreen(parentPosition)
                slider.getLocationOnScreen(sliderPosition)
                val shifted = MotionEvent.obtain(event)
                shifted.offsetLocation((parentPosition[0] - sliderPosition[0]).toFloat(),
                    (parentPosition[1] - sliderPosition[1]).toFloat())
                val handled = slider.dispatchTouchEvent(shifted)
                shifted.recycle()
                if (event.actionMasked == MotionEvent.ACTION_UP ||
                    event.actionMasked == MotionEvent.ACTION_CANCEL) forwardedSlider = null
                return handled
            }

            if (scoreSwipeCandidate) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_MOVE -> {
                        if (event.pointerCount != 1) {
                            // Keep multi-touch behavior with the original score child.
                            scoreSwipeCandidate = false
                            return super.dispatchTouchEvent(event)
                        }
                        if (!scoreSwipeActive) {
                            val dx = event.rawX - scoreSwipeDownX
                            val dy = event.rawY - scoreSwipeDownY
                            if (abs(dx) > dp(8) && abs(dx) > abs(dy) * 1.3f) {
                                // A horizontal gesture belongs to the score navigator,
                                // not to note selection or pitch dragging. Cancel the
                                // child's pending tap before redirecting the movement.
                                val cancel = MotionEvent.obtain(event)
                                cancel.action = MotionEvent.ACTION_CANCEL
                                super.dispatchTouchEvent(cancel)
                                cancel.recycle()
                                scoreSwipeActive = true
                            } else if (abs(dy) > dp(8) && abs(dy) > abs(dx) * 1.3f) {
                                // Preserve vertical dragging of notes.
                                scoreSwipeCandidate = false
                            }
                        }
                        if (scoreSwipeActive) {
                            val viewport = scoreSwipeViewport
                            if (viewport != null) {
                                viewport.scrollBy((scoreSwipeLastX - event.rawX).roundToInt(), 0)
                            }
                            scoreSwipeLastX = event.rawX
                            return true
                        }
                        scoreSwipeLastX = event.rawX
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val handledPan = scoreSwipeActive
                        scoreSwipeCandidate = false
                        scoreSwipeActive = false
                        if (handledPan) return true
                    }
                }
            }
            // If DOWN began in the (non-child) edge strip, claim it so Android
            // still sends MOVE/UP for a swipe started just below the toolbar.
            val handledByChild = super.dispatchTouchEvent(event)
            return handledByChild || (scoreSwipeCandidate &&
                event.actionMasked == MotionEvent.ACTION_DOWN)
        }
    }

    private fun snapshot(): EditorSnapshot =
        EditorSnapshot(model.notes(), editorBpm, selected, editOctave)

    private fun updateUndoButton() {
        if (::undoButton.isInitialized) {
            undoButton.isEnabled = undoHistory.isNotEmpty() && recorder == null && !countInActive && selectionRepeat == null
            undoButton.text = if (undoHistory.isEmpty()) "↶ やり直し" else "↶ やり直し (${undoHistory.size})"
        }
        if (::checkpointButton.isInitialized) {
            checkpointButton.isEnabled = recorder == null && !countInActive && selectionRepeat == null
        }
    }

    private fun sameScoreAndTempo(a: EditorSnapshot, b: EditorSnapshot): Boolean =
        a.notes == b.notes && a.bpm == b.bpm

    private fun remember(snapshot: EditorSnapshot) {
        // Consecutive identical score states consume undo slots without giving
        // users a meaningful restoration point, especially after a checkpoint.
        val last = undoHistory.peekLast()
        if (last != null && sameScoreAndTempo(last, snapshot)) return
        if (undoHistory.size >= maxUndoLevels) undoHistory.removeFirst()
        undoHistory.addLast(snapshot)
        updateUndoButton()
    }

    /** Store exactly the score currently on screen, including tempo and selection.
     * Unlike individual note edits, this explicitly creates an undo point.
     */
    private fun saveCheckpoint() {
        if (countInActive || recorder != null || closed) return
        stopPlayback()
        val current = snapshot()
        val previous = undoHistory.peekLast()
        if (previous != null && sameScoreAndTempo(previous, current)) {
            Toast.makeText(activity, UiLanguage.text(activity, "この状態はすでに履歴にあります"), Toast.LENGTH_SHORT).show()
            return
        }
        remember(current)
        Toast.makeText(activity, UiLanguage.text(activity, "現在の楽譜をやり直し履歴に一時保存しました"), Toast.LENGTH_SHORT).show()
    }

    /** Prevent half-completed mutations: either all changes succeed or restore immediately. */
    private fun editWithUndo(edit: () -> Unit) {
        val previous = snapshot()
        stopPlayback(keepSelectionRepeat = true)
        try {
            edit()
            if (previous.notes != model.notes() || previous.bpm != editorBpm) remember(previous)
        } catch (e: Exception) {
            model.restoreNotes(previous.notes)
            editorBpm = previous.bpm
            selected = aligned(previous.beat)
            editOctave = previous.octave
            updateTempo(previous.bpm)
            refreshScore()
            errorToast(e)
        }
    }

    private fun undo() {
        if (countInActive || recorder != null || undoHistory.isEmpty()) return
        stopPlayback(keepSelectionRepeat = true)
        preview.silence()
        val state = undoHistory.removeLast()
        model.restoreNotes(state.notes)
        editorBpm = state.bpm
        selected = aligned(state.beat)
        editOctave = state.octave
        updateTempo(state.bpm)
        refreshScore()
        updateUndoButton()
    }

    // One undo state per entire recording, not one state per recorded beat.
    private fun commitRecordingSnapshot() {
        recordingSnapshot?.let { remember(it) }
        recordingSnapshot = null
    }

    // BPM changes alone do not create entries in the undo history.
    private fun updateTempo(value: Double) {
        if (gameCapture != null || selectionRepeat != null || mediaRangeSelection != null) return
        val next = normalizeScoreBpm(value)
        if (editorBpm != next) {
            if (mediaPreview != null || mediaResumeAt != null) mediaSuspendForAdjustment() else stopPlayback()
        }
        editorBpm = next
        if (::gameBgmTrack.isInitialized) {
            gameBgm?.let { setBgmOffset(it.offsetMs) }
            updateBgmLead()
            invalidateTrainingTracks()
        }
        if (::mediaTrack.isInitialized) mediaUpdateUi()
        if (::tempoLabel.isInitialized) tempoLabel.text = "${formatScoreBpm(editorBpm)} BPM  （タップで数値入力）"
        if (::tempoBar.isInitialized && tempoBar.progress != editorBpm.roundToInt() - ScoreParser.MIN_BPM)
            tempoBar.progress = editorBpm.roundToInt() - ScoreParser.MIN_BPM
    }

    private fun askExactTempo() {
        if (selectionRepeat != null || mediaRangeSelection != null) return
        val field = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setSingleLine(true)
            setText(formatScoreBpm(editorBpm))
            setSelectAllOnFocus(true)
        }
        AlertDialog.Builder(activity)
            .setTitle(UiLanguage.text(activity, "楽譜のテンポ（10～200 BPM）"))
            .setView(field)
            .setNegativeButton(UiLanguage.text(activity, "キャンセル"), null)
            .setPositiveButton(UiLanguage.text(activity, "設定")) { _, _ ->
                val number = parseScoreBpm(field.text.toString())
                if (number == null)
                    Toast.makeText(activity, UiLanguage.text(activity, "10～200の数字を入力してください"), Toast.LENGTH_SHORT).show()
                else updateTempo(number)
            }.show()
    }

    private fun setCaptureUi(capturing: Boolean) {
        // Only the active recording button is enabled so it can cancel the count-in
        // or stop the microphone. The other start button must not change the start beat.
        for (b in editButtons) {
            b.isEnabled = !capturing || (b === activeRecordButton) || (b === backButton)
        }
        if (!capturing) updateUndoButton()
        if (::tempoBar.isInitialized) tempoBar.isEnabled = !capturing
        if (::autoAdvanceCheck.isInitialized) autoAdvanceCheck.isEnabled = !capturing
        if (::scoreView.isInitialized) scoreView.isEnabled = !capturing
        if (::applyButton.isInitialized) applyButton.isEnabled = !capturing
        if (::recordButton.isInitialized) {
            recordButton.isActivated = capturing && activeRecordButton === recordButton
            recordButton.text = if (recordButton.isActivated)
                "■ 録音を停止" else "● 先頭から録音"
        }
        if (::recordFromSelectionButton.isInitialized) {
            recordFromSelectionButton.isActivated = capturing && activeRecordButton === recordFromSelectionButton
            recordFromSelectionButton.text = if (recordFromSelectionButton.isActivated)
                "■ 録音を停止" else "● 選択位置から録音"
        }
        if (!capturing) activeRecordButton = null
        if (::mediaTrack.isInitialized) mediaUpdateUi()
    }

    private fun beginCountdown(startBeat: Int, sourceButton: Button, outputDevice: android.media.AudioDeviceInfo?) {
        if (closed || countInActive || recorder != null || playbackRunning) return
        recordStartBeat = startBeat.coerceIn(0, model.size - 1)
        selected = recordStartBeat
        syncSelection()
        moveToSelection()
        activeRecordButton = sourceButton
        countInActive = true
        val token = ++countdownToken
        preview.silence()
        setCaptureUi(true)
        countdownDisplay.visibility = View.INVISIBLE
        countdownDisplay.text = CountInClickSynth.COUNT_IN_BEATS.toString()
        recordingStatus.text = UiLanguage.text(activity, "録音開始まで") + " …"
        // A single PCM stream keeps every click on the audio sample clock.
        countdownPlayer = CountInClickPlayer(
            context = activity,
            bpm = editorBpm,
            externalOutput = outputDevice,
            startSlot = recordStartBeat,
            onCount = { remaining ->
                if (!closed && countInActive && token == countdownToken) {
                    countdownDisplay.text = remaining.toString()
                    countdownDisplay.visibility = View.VISIBLE
                    recordingStatus.text = "録音開始まで $remaining カウント（${formatScoreBpm(editorBpm)} BPM）"
                }
            },
            onFinished = { failure ->
                if (!closed && countInActive && token == countdownToken) {
                    countdownPlayer = null
                    countInActive = false
                    countdownDisplay.visibility = View.GONE
                    if (failure == null) {
                        startMicrophoneCapture(outputDevice)
                    } else {
                        setCaptureUi(false)
                        recordingStatus.text = "カウント音を再生できません: $failure"
                        Toast.makeText(activity, UiLanguage.text(activity, "録音を開始しませんでした: $failure"), Toast.LENGTH_LONG).show()
                    }
                }
            }
        ).also { it.start() }
    }

    private fun startMicrophoneCapture(outputDevice: android.media.AudioDeviceInfo?) {
        if (closed) return
        val start = recordStartBeat
        val audio = try {
            EditorRecordingPcm(java.io.File.createTempFile("editor_recording_", ".pcm", activity.cacheDir))
        } catch (e: Exception) {
            setCaptureUi(false)
            recordingStatus.text = activity.getString(R.string.editor_media_failed, e.message ?: "")
            return
        }
        val audioOffset = (start * 15000.0 / editorBpm).roundToLong()
        liveRecording = audio
        liveRecordingOffsetMs = audioOffset
        val capture = MelodyRecorder(
            bpm = editorBpm,
            maxBeats = (ScoreParser.MAX_BEATS - start) / gridSlots,
            slotsPerCapture = gridSlots,
            recordingPcm = audio,
            outputDevice = outputDevice,
            startSlot = start,
            onBeat = { index, midi ->
                activity.runOnUiThread {
                    if (closed || recorder !== captureRef) return@runOnUiThread
                    val target = start + index * gridSlots
                    if (target in 0 until ScoreParser.MAX_BEATS) {
                        // Save only once, before the first recording edit (including auto-extend).
                        commitRecordingSnapshot()
                        // Append complete measures without truncating the existing score.
                        val previousSize = model.size
                        while (target >= model.size && model.size < ScoreParser.MAX_BEATS)
                            model.appendRests(minOf(16, ScoreParser.MAX_BEATS - model.size))
                        if (model.size != previousSize) {
                            scoreView.refresh()
                            updateScrollbar()
                        }
                        if (midi == null) model.setRest(target, gridSlots)
                        else model.setPitch(target, midi % 12, midi / 12 - 1, gridSlots)
                        scoreView.invalidate()
                        recordingStatus.text = "録音中：第${target / 16 + 1}小節・${target % 16 + 1}番目の十六分音符位置を記録（${formatScoreBpm(editorBpm)} BPM）"
                    }
                }
            },
            onDone = { message ->
                activity.runOnUiThread {
                    if (closed || liveRecording !== audio) {
                        audio.file.delete()
                        return@runOnUiThread
                    }
                    // The cache is closed before this callback; replace the previous clip only
                    // after obtaining a complete, nonempty PCM recording.
                    liveRecording = null
                    if (audio.frames > 0 && audio.file.length() == audio.frames * 2L) {
                        val duration = (audio.frames / 48.0).roundToLong().coerceAtLeast(1L)
                        val file = StaffGameBgmFile(android.net.Uri.fromFile(audio.file),
                            activity.getString(R.string.editor_recorded_audio), "", "recording", duration)
                        val clip = EditorMediaClip(file, audio.file, audio.frames, audio.allPeaks())
                        editorMedia?.pcm?.delete()
                        editorMedia = clip
                        mediaOffsetMs = audioOffset
                        mediaPositionLocked = false
                    } else audio.file.delete()
                    // The last completed beat has been posted before this callback.
                    recorder = null
                    captureRef = null
                    selected = aligned(selected)
                    syncSelection()
                    recordingSnapshot = null
                    handler.removeCallbacks(recordUiStep)
                    setCaptureUi(false)
                    recordingStatus.text = message ?: "録音終了。内容を確認し、右上の「変更を反映」で保存してください。"
                }
            }
        )
        captureRef = capture
        recorder = capture
        recordingSnapshot = snapshot()
        recordingStatus.text = "マイクを準備しています…"
        mediaUpdateUi()
        capture.start()
        handler.post(recordUiStep)
    }

    private var captureRef: MelodyRecorder? = null

    private fun toggleRecording(fromStart: Boolean) {
        if (countInActive || recorder != null) { stopRecording(); return }
        if (recordingWarningDialog != null || selectionRepeat != null) return
        stopPlayback()
        if (mediaTask != null) return
        val startBeat = if (fromStart) 0 else selected
        val sourceButton = if (fromStart) recordButton else recordFromSelectionButton
        activity.ensureEditorMicrophonePermission {
            if (closed || gameMode || recorder != null || countInActive || recordingWarningDialog != null) return@ensureEditorMicrophonePermission
            val output = RecordingOutputRoute.select(activity)
            if (output != null && RecordingOutputRoute.wireless(output.type)) {
                val warning = AlertDialog.Builder(activity)
                    .setTitle(R.string.editor_record_wireless_title)
                    .setMessage(R.string.editor_record_wireless_message)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.editor_record_wireless_start) { _, _ ->
                        if (!closed && !gameMode && recorder == null && !countInActive)
                            beginCountdown(startBeat, sourceButton, output)
                    }.create()
                recordingWarningDialog = warning
                warning.setOnDismissListener { if (recordingWarningDialog === warning) recordingWarningDialog = null }
                warning.show()
            } else beginCountdown(startBeat, sourceButton, output)
        }
    }

    /** Also called by MainActivity.onStop(), so capture never continues in background. */
    fun stopRecording() {
        recordingWarningDialog?.dismiss()
        recordingWarningDialog = null
        if (scoreMediaPreview != null || selectionRepeat != null) stopPlayback()
        if(activity.isFinishing || activity.isDestroyed) mediaRemove()
        else { mediaStopPreview();mediaCancelTask() }
        gameRangeDialog?.dismiss()
        gameRangeMonitor?.stop()
        stopGamePlay()
        if (countInActive) {
            countInActive = false
            countdownToken++
            countdownPlayer?.cancel()
            countdownPlayer = null
            preview.silence()
            if (::countdownDisplay.isInitialized) countdownDisplay.visibility = View.GONE
            if (::recordingStatus.isInitialized) recordingStatus.text = "録音をキャンセルしました"
            if (::recordButton.isInitialized) setCaptureUi(false)
        }
        recorder?.stop()
        handler.removeCallbacks(recordUiStep)
    }

    private fun syncSelection() {
        updateSelectionRepeat()
        // Keep the pitch/octave guidance to a single line without implying
        // that the number buttons select the pitch C.
        octaveInfo.text = "音階・音域を指定（現在の音域：$editOctave）"
        scoreView.invalidate()
        if (::mediaTrack.isInitialized && mediaTrack.visibility == View.VISIBLE) mediaTrack.invalidate()
    }

    private fun updateScrollbar() {
        timeline.post {
            if (!::scoreScrollbar.isInitialized) return@post
            val available = (scoreView.scoreRight() - timeline.width).coerceAtLeast(0)
            scoreScrollbar.max = max(1, available)
            scoreScrollbar.isEnabled = gameCapture == null && available > 0 && selectionRepeat == null
            scoreScrollbar.progress = timeline.scrollX.coerceIn(0, available)
            updateScrollStatus()
        }
    }

    private var displayedScrollMeasure = -1
    private var displayedScrollMeasureCount = -1
    private fun updateScrollStatus() {
        if (!::scrollStatus.isInitialized) return
        val firstVisibleBeat = ((timeline.scrollX - scoreView.gameLeadPixels - scoreView.beatLeft(0)) / scoreView.beatWidth).coerceAtLeast(0)
        // The media may extend the scroll range, but it does not add score measures.
        val lastMeasure = model.size / ScoreParser.SLOTS_PER_BAR
        val currentMeasure = (firstVisibleBeat / 16 + 1).coerceIn(1, lastMeasure)
        // Avoid repeated text localization, layout and invalidation on every scroll pixel.
        if (currentMeasure != displayedScrollMeasure || lastMeasure != displayedScrollMeasureCount) {
            scrollStatus.text = "譜面の横移動：$currentMeasure / $lastMeasure 小節"
            displayedScrollMeasure = currentMeasure
            displayedScrollMeasureCount = lastMeasure
        }
        val limit = (scoreView.scoreRight() - timeline.width).coerceAtLeast(0)
        val canScrollLeft = gameCapture == null && timeline.scrollX > 0 && selectionRepeat == null
        val canScrollRight = gameCapture == null && timeline.scrollX < limit && selectionRepeat == null
        if (::scrollLeftButton.isInitialized && scrollLeftButton.isEnabled != canScrollLeft)
            scrollLeftButton.isEnabled = canScrollLeft
        if (::scrollRightButton.isInitialized && scrollRightButton.isEnabled != canScrollRight)
            scrollRightButton.isEnabled = canScrollRight
    }

    /** Move the visible score by one 4/4 measure without changing the selected beat. */
    private fun scrollByMeasure(direction: Int) {
        if (gameCapture != null || selectionRepeat != null) return
        val limit = (scoreView.scoreRight() - timeline.width).coerceAtLeast(0)
        val step = scoreView.beatWidth * 16
        val position = (timeline.scrollX + direction * step).coerceIn(0, limit)
        timeline.scrollTo(position, 0)
        updateScrollStatus()
    }

    private fun refreshScore() {
        scoreView.refresh()
        if (::gameBgmTrack.isInitialized) {
            gameBgm?.let { setBgmOffset(it.offsetMs) }
            updateBgmLead()
            invalidateTrainingTracks()
        }
        syncSelection()
        updateScrollbar()
        moveToSelection()
    }

    // Follow the rendered audio clock, without starting a new scroll animation
    // on each UI tick. Clamp at both ends to avoid padding the score.
    private fun followPlayback() {
        if (!playbackRunning || timeline.width <= 0) return
        val x = scoreView.gameLeadPixels + scoreView.playheadX(playbackSlot)
        val limit = (scoreView.scoreRight() - timeline.width).coerceAtLeast(0)
        val target = (x - timeline.width / 2).coerceIn(0, limit)
        if (!mediaPanningScore && timeline.scrollX != target) timeline.scrollTo(target, 0)
        scoreView.invalidate()
        if (scoreMediaPreview != null && ::mediaTrack.isInitialized) mediaTrack.invalidate()
    }

    private fun moveToSelection() {
        timeline.post {
            if (playbackRunning || mediaPreview != null || gameMode || selectionRepeat != null) return@post
            val left = scoreView.gameLeadPixels + scoreView.beatLeft(aligned(selected))
            val right = left + scoreView.beatWidth * gridSlots
            val start = timeline.scrollX
            when {
                right > start + timeline.width -> timeline.smoothScrollTo(
                    right - timeline.width + dp(12), 0)
                left < start -> timeline.smoothScrollTo(max(0, left - dp(12)), 0)
            }
        }
    }

    private fun chooseBeat(step: Int) {
        mediaRangeSelection?.let {
            it.select(aligned(step))
            updateMediaRangeStatus()
            return
        }
        stopPlayback(keepSelectionRepeat = true)
        selected = aligned(step)
        // Moving the cursor must not change the register for future input.
        syncSelection()
    }

    private fun previewIfChanged(before: ScoreNote, after: ScoreNote) {
        if (before == after || selectionRepeat != null) return
        if (after.frequency == null) preview.silence()
        else preview.play(after.frequency)
    }

    /** Make the selected beat a rest, just like placing an individual pitch:
     * no undo-history entry. The rest key remains in the pitch-entry controls.
     * Beat insertion (which shifts notes) still uses editWithUndo separately.
     */
    private fun setSelectedRest() {
        stopPlayback(keepSelectionRepeat = true)
        if ((selected until selected + gridSlots).any { model.noteAt(it).frequency != null }) {
            model.setRest(selected, gridSlots)
        }
        preview.silence()
        // A rest is an input unit even when the cell was already empty.
        if (autoAdvanceNotes && selectionRepeat == null) advanceToNextBeat(manual = false)
        else syncSelection()
    }

    private fun choosePitch(pitch: String) {
        stopPlayback(keepSelectionRepeat = true)
        val old = model.noteAt(selected)
        model.setPitch(selected, pitchNames.indexOf(pitch), editOctave, gridSlots)
        previewIfChanged(old, model.noteAt(selected))
        // Keep the chosen octave even when the next beat already has a note.
        if (autoAdvanceNotes && selectionRepeat == null) advanceToNextBeat(manual = false)
        else syncSelection()
    }

    /** Extend the score by one complete bar only when advancing past its end. */
    private fun advanceToNextBeat(manual: Boolean) {
        if (manual) stopPlayback(keepSelectionRepeat = true)
        if (selectionRepeat != null) {
            // Cursor navigation is allowed, but never append a measure during repeat.
            selected = (selected + gridSlots).coerceAtMost(model.size - gridSlots)
            syncSelection()
            return
        }
        if (selected + gridSlots >= model.size && model.size + 16 <= ScoreParser.MAX_BEATS) {
            val appendAndSelect = {
                model.appendRests(16)
                selected += gridSlots
                refreshScore()
            }
            // Manual structural edits retain an undo point; pitch-key entry
            // retains its existing no-per-note-undo behavior.
            if (manual) editWithUndo(appendAndSelect) else appendAndSelect()
            return
        }
        val next = (selected + gridSlots).coerceAtMost(model.size - gridSlots)
        selected = next
        syncSelection()
        moveToSelection()
    }

    private fun chooseOctave(value: Int) {
        // Register selector only. Never alter a note until a pitch key is pressed.
        stopPlayback(keepSelectionRepeat = true)
        editOctave = value
        syncSelection()
    }

    private fun placePitch(beat: Int, semitone: Int, octave: Int) {
        stopPlayback(keepSelectionRepeat = true)
        selected = aligned(beat)
        editOctave = octave.coerceIn(1, 6)
        val before = model.noteAt(selected)
        model.setPitch(selected, semitone, editOctave, gridSlots)
        previewIfChanged(before, model.noteAt(selected))
        syncSelection()
    }

    private fun updateGridButtons() {
        gridButtons.forEachIndexed { i, b ->
            val active = gridSlots == (4 shr i)
            b.setTextColor(if (active) blue else ink)
            b.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    /** System Back only: stay in the same editor dialog and preserve the draft. */
    private fun returnToEditingFromSystemBack() {
        if (closed || !gameMode || returnToEditingAfterGameStop) return
        if (gameCapture != null) {
            // AudioRecord/BGM release is asynchronous. Do not expose the editor
            // recording controls until the existing onDone callback releases capture.
            returnToEditingAfterGameStop = true
            stopGamePlay()
        } else {
            toggleGameMode()
        }
    }

    private fun updateGameSystemBack() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (gameMode && !closed) {
                if (gameSystemBackCallback == null) {
                    val callback = OnBackInvokedCallback { returnToEditingFromSystemBack() }
                    dialog.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                        OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
                    gameSystemBackCallback = callback
                }
            } else {
                gameSystemBackCallback?.let {
                    dialog.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it)
                }
                gameSystemBackCallback = null
            }
        }
    }

    /** Switch panels without rebuilding the score, changing its notes or losing the draft. */
    private fun toggleGameMode() {
        if (closed || countInActive || recorder != null || gameCapture != null) return
        // Flush the selected song in either direction, including edits made in
        // the staff panel, even when Play was never pressed.
        if (!saveCurrentGameBgm()) return
        gameRouteWarningDialog?.dismiss()
        gameRouteWarningDialog = null
        gameStartToken++
        if (gameMode) {
            editingBaselineNotes = model.notes()
            editingBaselineBpm = editorBpm
            gameTrace.clear()
            clearGameResult()
        }
        stopPlayback()
        preview.silence()
        if (!gameMode) {
            editingScrollY = editorScrolling.scrollY
            if (staffGameEditedSinceEntry(editingBaselineNotes, editingBaselineBpm,
                    model.notes(), editorBpm)) {
                remember(snapshot())
            }
        }
        gameMode = !gameMode
        if (gameMode) syncTrainingOutput()
        mediaCancelTask();mediaUpdateUi()
        updateGameSystemBack()
        gameBgmRequest++
        gameBgmDialog?.dismiss(); gameBgmDialog = null
        updateBgmUi()
        editingControls.visibility = if (gameMode) View.GONE else View.VISIBLE
        gameControls.visibility = if (gameMode) View.VISIBLE else View.GONE
        gamePlayRow.visibility = if (gameMode) View.VISIBLE else View.GONE
        gameResultLabel.visibility = if (gameMode) View.VISIBLE else View.GONE
        // Keep Back available, but remove editing actions while playing the score as a game.
        val editVisibility = if (gameMode) View.GONE else View.VISIBLE
        undoButton.visibility = editVisibility
        checkpointButton.visibility = editVisibility
        applyButton.visibility = editVisibility
        backButton.text = if (gameMode) activity.getString(R.string.staff_back_to_main) else "戻る"
        // Single-line TextView enables horizontal scrolling by default, which can
        // bypass width-based auto-sizing. Disable it for the longer game label.
        backButton.setHorizontallyScrolling(!gameMode)
        backButton.layoutParams = (backButton.layoutParams as LinearLayout.LayoutParams).apply {
            width = dp(if (gameMode) 124 else 52)
        }
        gameModeButton.text = activity.getString(
            if (gameMode) R.string.staff_mode_edit else R.string.staff_mode_game)
        // This button navigates to the other panel; it is not a grid selection.
        gameModeButton.setTypeface(null, Typeface.NORMAL)
        updateGridButtons()
        // Switching grids can change the score width; request a fresh layout.
        refreshScore()
        scoreViewport.invalidate()
        // The editor selection and the judgment bar are independent.
        val mode = gameMode
        editorScrolling.post {
            if (!closed && gameMode == mode) {
                editorScrolling.scrollTo(0, if (mode) 0 else editingScrollY)
            }
        }
    }

    fun isShowing(): Boolean = ::dialog.isInitialized && dialog.isShowing

    // The same views and editor model survive rotation. Only layout parameters
    // and visibility change; the audio clock, undo stack and draft are untouched.
    fun setLandscape(landscape: Boolean) {
        if (!::editorScrolling.isInitialized || landscapeMode == landscape) return
        landscapeMode = landscape
        editorScrolling.visibility = if (landscape) View.GONE else View.VISIBLE
        pinnedScore.layoutParams = (pinnedScore.layoutParams as LinearLayout.LayoutParams).apply {
            height = if (landscape) 0 else ViewGroup.LayoutParams.WRAP_CONTENT
            weight = if (landscape) 1f else 0f
        }
        scoreViewport.layoutParams = (scoreViewport.layoutParams as LinearLayout.LayoutParams).apply {
            height = if (landscape) 0 else ViewGroup.LayoutParams.WRAP_CONTENT
            weight = if (landscape) 1f else 0f
        }
        timeline.layoutParams = (timeline.layoutParams as FrameLayout.LayoutParams).apply {
            height = if (landscape) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
        }
        scoreView.setFitHeight(landscape)
        scoreViewport.invalidate()
        // Refresh after the resized window has been laid out, not against its old width.
        timeline.post {
            if (closed) return@post
            if (playbackRunning) followPlayback()
            if (::mediaTrack.isInitialized) mediaTrack.invalidate()
            updateScrollbar()
        }
    }

    fun show(landscape: Boolean) {
        // Pinned header: toolbar, score and horizontal navigator stay visible.
        // Only tempo, recording and note-editing controls scroll vertically.
        pinnedScore = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(9), 0, dp(9), dp(2))
            setBackgroundColor(colors.surface)
        }
        val controlsRoot = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(9), dp(6), dp(9), dp(13))
            setBackgroundColor(colors.surface)
        }
        // BPM is shared; the two lower control panels are mutually exclusive.
        editingControls = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        gameControls = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val root = editingControls
        gamePlayButton = transportButton("▶Play") { toggleGamePlay(false) }
        gameRecButton = transportButton("● REC＋Play") { toggleGamePlay(true) }
        gamePlayRow = row(gamePlayButton, gameRecButton, height = 48).apply { visibility = View.GONE }
        append(controlsRoot, gamePlayRow, 6)
        mediaHelpLabel = label(activity.getString(R.string.editor_media_help), 12f, muted).apply {
            visibility = View.GONE
        }
        append(controlsRoot, mediaHelpLabel, 3)
        val tempoRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val minusTempo = button("−1") { updateTempo(editorBpm - 1) }
        tempoRow.addView(minusTempo, LinearLayout.LayoutParams(dp(57), dp(38)))
        tempoLabel = label("", 15f, blue).apply {
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setOnClickListener { if (recorder == null && !countInActive && gameCapture == null) askExactTempo() }
        }
        tempoRow.addView(tempoLabel, LinearLayout.LayoutParams(0, dp(38), 1f))
        val plusTempo = button("+1") { updateTempo(editorBpm + 1) }
        gameTempoButtons.addAll(listOf(minusTempo, plusTempo))
        tempoRow.addView(plusTempo, LinearLayout.LayoutParams(dp(57), dp(38)))
        append(controlsRoot, tempoRow, 6)
        tempoBar = SeekBar(activity).apply {
            max = ScoreParser.MAX_BPM - ScoreParser.MIN_BPM
            progress = editorBpm.roundToInt() - ScoreParser.MIN_BPM
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) updateTempo((progress + ScoreParser.MIN_BPM).toDouble())
                }
                override fun onStartTrackingTouch(bar: SeekBar?) { }
                override fun onStopTrackingTouch(bar: SeekBar?) { }
            })
        }
        // Use the same native wrap-content height as the other setting sliders.
        // Keep native touch dispatch; no separate touch-coordinate translation.
        append(controlsRoot, tempoBar)
        append(controlsRoot, editingControls)
        append(controlsRoot, gameControls)
        val keyRow=LinearLayout(activity).apply {
            orientation=LinearLayout.HORIZONTAL
            gravity=Gravity.CENTER_VERTICAL
        }
        val lower=button("−") { setGameKey(gameKey-1) }
        val higher=button("+") { setGameKey(gameKey+1) }
        gameTempoButtons.addAll(listOf(lower,higher))
        keyLabel=label("",15f,blue).apply {
            gravity=Gravity.CENTER
            setTypeface(typeface,Typeface.BOLD)
            setOnClickListener { setGameKey(0) }
        }
        setGameKey(0)
        keyRow.addView(lower,LinearLayout.LayoutParams(dp(57),dp(38)))
        keyRow.addView(keyLabel,LinearLayout.LayoutParams(0,dp(38),1f))
        keyRow.addView(higher,LinearLayout.LayoutParams(dp(57),dp(38)))
        append(gameControls,keyRow,4)
        gameBgmAddButton = button(activity.getString(R.string.staff_bgm_add)) { chooseGameBgm() }
        gameBgmRemoveButton = button(activity.getString(R.string.staff_bgm_remove)) { removeGameBgm() }
        append(gameControls, row(gameBgmAddButton, gameBgmRemoveButton, height = 42), 4)
        gameBgaControls = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        gameAudioStatus = label("", 13f, ink)
        append(gameBgaControls, gameAudioStatus, 6)
        gameAudioChoose = button(activity.getString(R.string.training_audio_choose)) { chooseGameBgm(audioOnly = true) }
        gameAudioReset = button(activity.getString(R.string.training_audio_reset)) { changeGameAudio(null) }
        for (control in listOf(gameAudioChoose, gameAudioReset)) {
            control.setPadding(dp(3), 0, dp(3), 0)
            control.setSingleLine(true)
            control.setHorizontallyScrolling(false)
            control.setAutoSizeTextTypeUniformWithConfiguration(9, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }
        append(gameBgaControls, row(gameAudioChoose, gameAudioReset, height = 48).apply {
            isBaselineAligned = false
        }, 3)
        gameBgaLabel = label(activity.getString(R.string.staff_bga_transparency, 50), 14f, ink)
        append(gameBgaControls, gameBgaLabel, 8)
        gameBgaBar = SeekBar(activity).apply {
            max = 20
            progress = 10
            contentDescription = activity.getString(R.string.staff_bga_transparency, 50)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val bgm = gameBgm ?: return
                    if (!fromUser || !bgm.file.isVideo || gameCapture != null) return
                    gameBgm = bgm.copy(bgaTransparency = progress * 5)
                    updateBgmUi()
                }
                override fun onStartTrackingTouch(bar: SeekBar?) { }
                override fun onStopTrackingTouch(bar: SeekBar?) { saveCurrentGameBgm() }
            })
        }
        append(gameBgaControls, gameBgaBar)
        append(gameBgaControls, label(activity.getString(R.string.staff_bga_note), 12f, muted))
        append(gameControls, gameBgaControls)
        for (beats in STAFF_GAME_COUNT_OPTIONS) {
            val label = if (beats == 0) activity.getString(R.string.staff_game_count_none)
                else activity.getString(R.string.staff_game_count_option, beats)
            gameCountButtons.add(button(label) {
                selectGameCount(beats, userSelection = true)
            }.apply {
                val active = beats == gameCountInBeats
                setTextColor(if (active) blue else ink)
                setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
                isSelected = active
            })
        }
        append(gameControls, row(*gameCountButtons.toTypedArray(), height = 40), 6)
        gameEchoCheck = CheckBox(activity).apply {
            text = trainingLabel("スピーカー出力音の回り込みを抑制",
                "Reduce speaker echo", "抑制喇叭回音")
            setTextColor(ink)
            isChecked = editorSettings.getBoolean("game_echo_cancel", false)
            setOnCheckedChangeListener { _, checked ->
                editorSettings.edit().putBoolean("game_echo_cancel", checked).apply()
            }
            setOnClickListener {
                if (isChecked) {
                    val notice = AlertDialog.Builder(activity)
                        .setTitle(trainingLabel("スピーカー出力音の回り込み抑制", "Speaker echo reduction", "喇叭回音抑制"))
                        .setMessage(trainingLabel(
                            "この機能は試験的なものです。\n端末や使用環境によっては、伴奏の音が入力音声に影響を与え、音程判定が不安定になることがあります。\nまた、録音した声に歪みが生じることがあります。",
                            "This feature is experimental. Depending on your device and surroundings, backing audio may interfere with microphone input and make pitch detection unstable.\nYour recorded voice may also sound distorted.",
                            "此功能仍在試驗階段。依裝置與使用環境而異，伴奏聲可能會影響麥克風輸入，導致音高判定不穩定。\n錄下的人聲也可能出現失真。"))
                        .setPositiveButton(android.R.string.ok, null).create()
                    val host = gameEchoCheck.rootView
                    fun fitNotice() {
                        val available = host.width.takeIf { it > 0 } ?: activity.resources.displayMetrics.widthPixels
                        val width = minOf(available * 94 / 100, dp(560)).coerceAtLeast(1)
                        notice.window?.apply {
                            setGravity(Gravity.CENTER)
                            setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
                        }
                    }
                    val resize = View.OnLayoutChangeListener { _, l, _, r, _, oldL, _, oldR, _ ->
                        if (r - l != oldR - oldL && notice.isShowing) fitNotice()
                    }
                    notice.setOnDismissListener { host.removeOnLayoutChangeListener(resize) }
                    notice.show()
                    fitNotice()
                    host.addOnLayoutChangeListener(resize)
                }
            }
        }
        append(gameControls, gameEchoCheck, 6)
        gameNoiseThresholdLabel = TextView(activity).apply {
            textSize = 15f
            setTextColor(blue)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        updateGameNoiseThresholdLabel()
        append(gameControls, gameNoiseThresholdLabel, 8)
        gameNoiseThresholdBar = SeekBar(activity).apply {
            max = 90
            progress = (gameNoiseThresholdPercent - 50) / 5
            contentDescription = activity.getString(R.string.staff_game_noise_threshold_title)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser || gameCapture != null) return
                    gameNoiseThresholdPercent = 50 + 5 * progress
                    editorSettings.edit().putInt("game_noise_threshold_percent", gameNoiseThresholdPercent).apply()
                    updateGameNoiseThresholdLabel()
                }
                override fun onStartTrackingTouch(bar: SeekBar?) { }
                override fun onStopTrackingTouch(bar: SeekBar?) { }
            })
        }
        append(gameControls, gameNoiseThresholdBar)
        gameToleranceLabel = TextView(activity).apply {
            textSize = 15f
            setTextColor(blue)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        updateGameToleranceLabel()
        append(gameControls, gameToleranceLabel, 8)
        gameToleranceBar = SeekBar(activity).apply {
            max = 14
            progress = gameTolerancePercent - 1
            contentDescription = activity.getString(R.string.staff_game_tolerance_title)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser || gameCapture != null) return
                    gameTolerancePercent = (progress + 1).coerceIn(1, 15)
                    editorSettings.edit().putInt("game_pitch_tolerance_percent", gameTolerancePercent).apply()
                    updateGameToleranceLabel()
                }
                override fun onStartTrackingTouch(bar: SeekBar?) { }
                override fun onStopTrackingTouch(bar: SeekBar?) { }
            })
        }
        append(gameControls, gameToleranceBar)
        gamePitchRangeButton = button(activity.getString(R.string.staff_game_range_title)) {
            showGamePitchRangeTable()
        }
        append(gameControls, row(gamePitchRangeButton, height = 40), 6)
        updateTempo(editorBpm)
        timeline = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = true
            isFillViewport = true
        }
        scoreView = StaffScoreView(activity, model,
            selectedBeat = { selected },
            playbackPosition = { if (mediaPreview != null) mediaPlaybackSlot else if (playbackRunning) playbackSlot else null },
            gridSlots = { gridSlots },
            editingEnabled = { !gameMode },
            rangeSelecting = { mediaRangeSelection != null },
            rangeHighlight = { mediaRangeSelection?.highlightedSlots() },
            trainingKey = { if (gameMode) gameKey else 0 },
            gamePitchTrace = { if (gameMode) gameTrace else emptyList() },
            onBeat = { chooseBeat(it) },
            onStaffNote = { beat, natural, octave ->
                if (!gameMode) placePitch(beat, natural, octave)
            },
            onHorizontalPan = { pixels -> if (!gameMode && selectionRepeat == null) timeline.scrollBy(pixels, 0) })
        timeline.addView(scoreView, android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        gameBgaView = StaffGameBgaView(activity, colors.staffBackground)
        scoreViewport = GameScoreViewport(activity).apply {
            addView(gameBgaView, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(timeline, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        append(pinnedScore, scoreViewport, 0)
        gameBgmTrack = GameBgmTrackView(activity).apply {
            visibility = View.GONE
            contentDescription = activity.getString(R.string.staff_bgm_track_description)
        }
        gameAudioTrack = GameBgmTrackView(activity, secondary = true).apply {
            visibility = View.GONE
            contentDescription = activity.getString(R.string.training_audio_position)
        }
        for (track in listOf(gameBgmTrack, gameAudioTrack))
            pinnedScore.addView(track, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        updateBgmUi()
        mediaTrack=EditorMediaTrackView(activity).apply { visibility=View.GONE;contentDescription=activity.getString(R.string.editor_media_drag) }
        pinnedScore.addView(mediaTrack,LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,dp(66)))
        mediaPlayButton=transportButton(activity.getString(R.string.editor_media_play)){toggleMediaPreview()}
        mediaRepeatButton=transportButton(activity.getString(R.string.editor_media_repeat_selection)){toggleSelectionRepeat()}
        mediaGenerateButton=button(activity.getString(R.string.editor_media_generate)){mediaGenerate()}
        mediaRedetectLeftButton=repeatEditButton(activity.getString(R.string.editor_media_redetect_left)){mediaRedetect(true)}
        mediaRedetectRightButton=repeatEditButton(activity.getString(R.string.editor_media_redetect_right)){mediaRedetect(false)}
        mediaRangeButton=button(activity.getString(R.string.editor_media_range)){beginMediaRangeSelection()}
        mediaRangeConfirm=button(activity.getString(R.string.editor_media_range_confirm)){confirmMediaRangeDetection()}
        mediaRangeCancel=button(activity.getString(android.R.string.cancel)){finishMediaRangeSelection()}
        for (b in arrayOf(mediaPlayButton, mediaRepeatButton, mediaGenerateButton, mediaRedetectLeftButton, mediaRedetectRightButton,
            mediaRangeButton, mediaRangeConfirm, mediaRangeCancel)) {
            b.minWidth = 0; b.minimumWidth = 0
            b.setPadding(dp(2), 0, dp(2), 0)
            b.gravity = Gravity.CENTER
            b.setSingleLine(true)
            b.setHorizontallyScrolling(false)
            b.setAutoSizeTextTypeUniformWithConfiguration(9, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }
        // Auto-sized labels can have different baselines. Keep the button edges aligned.
        fun mediaButtonRow(vararg buttons: Button) = row(*buttons, height = 40).apply {
            isBaselineAligned = false
        }
        mediaNormalActions=LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL
            append(this, mediaButtonRow(mediaPlayButton, mediaRepeatButton, mediaGenerateButton))
            append(this, mediaButtonRow(mediaRedetectLeftButton, mediaRangeButton, mediaRedetectRightButton))
        }
        mediaRangeStatus=label("", 12f, blue).apply {
            gravity = Gravity.CENTER
            setMinHeight(dp(40))
            setPadding(dp(2),0,dp(2),0)
        }
        mediaRangeActions=LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL
            visibility=View.GONE
            append(this,mediaRangeStatus)
            append(this, mediaButtonRow(mediaRangeCancel, mediaRangeConfirm))
        }
        mediaActionRow=LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL
            visibility=View.GONE
            append(this,mediaNormalActions)
            append(this,mediaRangeActions)
        }
        append(pinnedScore,mediaActionRow)
        val divisions = listOf("四分音符" to 4, "八分音符" to 2, "十六分音符" to 1)
        fun changeGrid(slots: Int) {
            if (countInActive || recorder != null || gameCapture != null || gridSlots == slots) return
            stopPlayback(keepSelectionRepeat = !gameMode)
            if (gameMode) {
                gameGridSlots = slots
                editorSettings.edit().putInt("game_grid_slots", slots).apply()
            } else {
                editingGridSlots = slots
                selected = aligned(selected)
            }
            updateGridButtons()
            refreshScore()
            mediaUpdateUi()
            if (gameMode) scoreViewport.invalidate()
        }
        // All four controls share the same geometry and text layout. Only
        // the mode button's tint and text color differ from the grid buttons.
        fun configureGridRowButton(b: Button) = b.apply {
            minWidth = 0; minimumWidth = 0
            minHeight = 0; minimumHeight = 0
            setPadding(0, 0, 0, 0)
            gravity = Gravity.CENTER
            textSize = 12f
            setSingleLine(true)
            setHorizontallyScrolling(false)
            setAutoSizeTextTypeUniformWithConfiguration(
                9, 12, 1, android.util.TypedValue.COMPLEX_UNIT_SP
            )
        }
        divisions.forEach { (caption, slots) ->
            gridButtons.add(configureGridRowButton(button(caption) { changeGrid(slots) }).apply {
                setTextColor(if (slots == gridSlots) blue else ink)
                setTypeface(null, if (slots == gridSlots) Typeface.BOLD else Typeface.NORMAL)
            })
        }
        gameModeButton = configureGridRowButton(
            button(activity.getString(R.string.staff_mode_game)) { toggleGameMode() }
        ).apply {
            setTypeface(null, Typeface.NORMAL)
            styleNavigationButton(this)
        }
        append(pinnedScore, row(*(gridButtons + gameModeButton).toTypedArray(), height = 36).apply {
            // Baseline alignment can move equal-height buttons when text metrics differ.
            isBaselineAligned = false
            gravity = Gravity.CENTER_VERTICAL
        }, 0)
        val scrollPanel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(1), dp(8), dp(2))
            setBackgroundColor(colors.panel)
        }
        scrollStatus = label("譜面の横移動", 13f, blue).apply {
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
        }
        append(scrollPanel, scrollStatus)
        scoreScrollbar = android.widget.SeekBar(activity).apply {
            max = 1
            progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(blue)
            thumbTintList = android.content.res.ColorStateList.valueOf(blue)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(colors.track)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser && gameCapture == null && selectionRepeat == null) timeline.scrollTo(progress, 0)
                }
                override fun onStartTrackingTouch(bar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(bar: android.widget.SeekBar?) {}
            })
        }
        // Keep the SeekBar's original WRAP_CONTENT height and its expanded touch zone.
        // Only its horizontal width shrinks to make room for one-measure buttons.
        val scrollControls = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        scrollLeftButton = LocalizedButton(activity).apply {
            text = "◀"
            isAllCaps = false
            textSize = 19f
            minWidth = 0
            minimumWidth = 0
            setPadding(0, 0, 0, 0)
            contentDescription = UiLanguage.text(activity, "前の小節を表示")
            setOnClickListener { scrollByMeasure(-1) }
        }
        scrollRightButton = LocalizedButton(activity).apply {
            text = "▶"
            isAllCaps = false
            textSize = 19f
            minWidth = 0
            minimumWidth = 0
            setPadding(0, 0, 0, 0)
            contentDescription = UiLanguage.text(activity, "次の小節を表示")
            setOnClickListener { scrollByMeasure(1) }
        }
        scrollControls.addView(scrollLeftButton, LinearLayout.LayoutParams(dp(44), dp(40)))
        scrollControls.addView(scoreScrollbar, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        scrollControls.addView(scrollRightButton, LinearLayout.LayoutParams(dp(44), dp(40)))
        append(scrollPanel, scrollControls)
        append(pinnedScore, scrollPanel, 1)
        timeline.setOnScrollChangeListener { _, _, _, _, _ ->
            if (selectionRepeat != null) {
                val fixed = repeatScrollX.coerceIn(0, (scoreView.scoreRight() - timeline.width).coerceAtLeast(0))
                if (timeline.scrollX != fixed) {
                    timeline.scrollTo(fixed, 0)
                    return@setOnScrollChangeListener
                }
            }
            val available = (scoreView.scoreRight() - timeline.width).coerceAtLeast(0)
            val progress = timeline.scrollX.coerceIn(0, available)
            if (scoreScrollbar.progress != progress) scoreScrollbar.progress = progress
            updateScrollStatus()
            if (gameMode) { scoreViewport.invalidate(); invalidateTrainingTracks() }
            else if (::mediaTrack.isInitialized) mediaTrack.invalidate()
        }
        timeline.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) {
                val limit = (scoreView.scoreRight() - timeline.width).coerceAtLeast(0)
                if (playbackRunning) followPlayback()
                else if (timeline.scrollX > limit) timeline.scrollTo(limit, 0)
                updateScrollbar()
                if (gameMode) invalidateTrainingTracks()
                else if (::mediaTrack.isInitialized) mediaTrack.invalidate()
            }
        }
        playFromStartButton = transportButton("▶最初から再生") { togglePlayback(fromStart = true) }
        playFromCurrentButton = transportButton("▶選択位置から再生") { togglePlayback(fromStart = false) }
        for (b in arrayOf(playFromStartButton, playFromCurrentButton)) {
            b.setPadding(dp(2), 0, dp(2), 0)
            b.maxLines = 2
            b.setAutoSizeTextTypeUniformWithConfiguration(
                10, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP
            )
        }
        mediaLoadButton=button(activity.getString(R.string.editor_media_load)){mediaChoose()}
        mediaRemoveButton=button(activity.getString(R.string.editor_media_remove)){mediaRemove()}.apply{isEnabled=false}
        mediaDetails=LinearLayout(activity).apply{orientation=LinearLayout.VERTICAL;visibility=View.GONE}
        append(mediaDetails,row(*listOf(-100L,-10L,10L,100L).map{delta->
            button("${if(delta>0)"+" else ""}$delta ms"){if(!mediaBusy())mediaSetOffset(mediaOffsetMs+delta)}
                .apply{minWidth=0;minimumWidth=0;setPadding(0,0,0,0);textSize=12f}
                .also { mediaOffsetButtons.add(it) }
        }.toTypedArray(),height=38))
        mediaThresholdLabel=label(activity.getString(R.string.editor_media_threshold,mediaThreshold),13f,blue)
        append(mediaDetails,mediaThresholdLabel,4)
        append(mediaDetails,SeekBar(activity).apply{
            max=99;progress=mediaThreshold-1
            setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener{
                override fun onProgressChanged(bar:SeekBar?,p:Int,fromUser:Boolean){if(fromUser && selectionRepeat == null){mediaThreshold=p+1
                    mediaThresholdLabel.text=activity.getString(R.string.editor_media_threshold,mediaThreshold)
                    editorSettings.edit().putInt("media_score_rms_milli",mediaThreshold).apply()}}
                override fun onStartTrackingTouch(bar:SeekBar?)=Unit
                override fun onStopTrackingTouch(bar:SeekBar?)=Unit
            })
        })
        append(root,mediaDetails)
        append(root, row(playFromStartButton, playFromCurrentButton, height = 48), 6)
        append(root,row(mediaLoadButton,mediaRemoveButton,height=44),6)
        append(root, label("鼻歌・口笛から楽譜を作成（録音した範囲だけ上書き）", 13f, muted), 9)
        recordButton = transportButton("● 先頭から録音") { toggleRecording(fromStart = true) }
        recordFromSelectionButton = transportButton("● 選択位置から録音") {
            toggleRecording(fromStart = false)
        }
        append(root, row(recordButton, recordFromSelectionButton, height = 48), 3)
        countdownDisplay = label(CountInClickSynth.COUNT_IN_BEATS.toString(), 44f, blue).apply {
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            visibility = View.GONE
            setBackgroundColor(colors.panel)
            contentDescription = UiLanguage.text(activity, "録音開始までの残りカウント")
        }
        append(root, countdownDisplay, 3)
        recordingStatus = label("8カウント後に入力音声の音符化が開始されます。", 12f, muted)
        append(root, recordingStatus, 3)
        append(root, row(
            twoLineButton("休符を挿入\n（後ろを1マスずらす）") {
                editWithUndo {
                    val extended = model.insertRestAndShift(selected, gridSlots)
                    preview.silence()
                    refreshScore()
                    Toast.makeText(activity,
                        UiLanguage.text(activity, if (extended) "休符を挿入し、末尾に1小節追加しました" else "休符を挿入しました"),
                        Toast.LENGTH_SHORT).show()
                }
            },
            twoLineButton("選択マスを削除\n（後ろを詰める）") {
                editWithUndo {
                    model.deleteBeatAndCloseGap(selected, gridSlots)
                    preview.silence()
                    refreshScore()
                }
            }, height = 62
        ), 4)
        append(root, label("※ 4/4を維持：挿入時は末尾の休符を利用し、足りなければ1小節追加。", 11f, muted), 3)
        append(root, row(
            button("末尾に小節追加") {
                editWithUndo {
                    model.appendRests(16)
                    selected = model.size - 16
                    refreshScore()
                }
            },
            button("末尾に4小節追加") {
                editWithUndo {
                    model.appendRests(64)
                    selected = model.size - 64
                    refreshScore()
                }
            }, height = 42
        ), 4)
        append(root, row(
            button("選択小節の後に1小節挿入") {
                val index = ((selected / 16) + 1) * 16
                editWithUndo {
                    model.insertRests(index.coerceAtMost(model.size), 16)
                    selected = aligned(index)
                    refreshScore()
                }
            }, height = 40
        ), 4)
        append(root, row(
            button("選択小節を\n削除") {
                if (model.size <= ScoreParser.SLOTS_PER_BAR) {
                    Toast.makeText(activity, UiLanguage.text(activity, "最低1小節は残します"), Toast.LENGTH_SHORT).show()
                    return@button
                }
                // Capture the selected bar before showing the confirmation dialog.
                val beatToDelete = selected
                val deleteOne = {
                    editWithUndo {
                        model.removeSelectedMeasure(beatToDelete)
                        selected = aligned(beatToDelete)
                        refreshScore()
                    }
                }
                if (model.selectedMeasureHasNotes(beatToDelete)) {
                    AlertDialog.Builder(activity)
                        .setTitle(UiLanguage.text(activity, "選択小節を削除しますか？"))
                        .setMessage(UiLanguage.text(activity, "選択した小節の4拍に音符があります。取り消しは「↶ 戻す」で可能です。"))
                        .setNegativeButton(UiLanguage.text(activity, "キャンセル"), null)
                        .setPositiveButton(UiLanguage.text(activity, "削除")) { _, _ -> deleteOne() }
                        .show()
                } else deleteOne()
            },
            button("選択小節より後の\n小節全削除") {
                val keep = ((selected / 16) + 1) * 16
                val tail = (model.size - keep).coerceAtLeast(0)
                if (tail == 0) {
                    Toast.makeText(activity, UiLanguage.text(activity, "選択小節より後に削除する音符位置はありません"), Toast.LENGTH_SHORT).show()
                    return@button
                }
                val pitched = (keep until model.size).count { model.noteAt(it).frequency != null }
                AlertDialog.Builder(activity)
                    .setTitle(UiLanguage.text(activity, "選択小節より後をすべて削除しますか？"))
                    .setMessage(UiLanguage.text(activity, "第${selected / 16 + 1}小節まで残し、後ろの${tail}個の十六分音符位置（音符${pitched}個）を削除します。\n「↶ 戻す」で取り消せます。"))
                    .setNegativeButton(UiLanguage.text(activity, "キャンセル"), null)
                    .setPositiveButton(UiLanguage.text(activity, "全削除")) { _, _ ->
                        editWithUndo {
                            model.removeAllMeasuresAfter(selected)
                            selected = aligned(selected)
                            refreshScore()
                        }
                    }.show()
            }, height = 64
        ), 4)

        append(root, row(
            twoLineButton("すべての音符を\n1オクターブ下げる") {
                editWithUndo {
                    val moved = model.transposeAllOctaves(-1)
                    val note = model.noteAt(selected)
                    editOctave = note.label.lastOrNull()?.digitToIntOrNull()?.coerceIn(1, 6)
                        ?: (editOctave - 1).coerceIn(1, 6)
                    refreshScore()
                    Toast.makeText(activity, UiLanguage.text(activity, "${moved}音を1オクターブ下げました"), Toast.LENGTH_SHORT).show()
                }
            },
            twoLineButton("すべての音符を\n1オクターブ上げる") {
                editWithUndo {
                    val moved = model.transposeAllOctaves(1)
                    val note = model.noteAt(selected)
                    editOctave = note.label.lastOrNull()?.digitToIntOrNull()?.coerceIn(1, 6)
                        ?: (editOctave + 1).coerceIn(1, 6)
                    refreshScore()
                    Toast.makeText(activity, UiLanguage.text(activity, "${moved}音を1オクターブ上げました"), Toast.LENGTH_SHORT).show()
                }
            }, height = 62
        ), 4)

        append(root, row(
            repeatEditButton("◀ 前の位置") { chooseBeat((aligned(selected) - gridSlots).coerceAtLeast(0)); moveToSelection() },
            repeatEditButton("休符") { setSelectedRest() },
            repeatEditButton("次の位置 ▶") { advanceToNextBeat(manual = true) }, height = 40
        ), 4)

        // One header serves both the pitch-name and octave controls.
        octaveInfo = label("", 13f).apply { gravity = Gravity.CENTER }
        append(root, octaveInfo, 12)
        // These number buttons select the octave for the NEXT pitch input only.
        // Existing notes are never rewritten merely by changing this register.
        append(root, row(
            repeatEditButton("1") { chooseOctave(1) }, repeatEditButton("2") { chooseOctave(2) },
            repeatEditButton("3") { chooseOctave(3) }, repeatEditButton("4") { chooseOctave(4) },
            repeatEditButton("5") { chooseOctave(5) }, repeatEditButton("6") { chooseOctave(6) }, height = 38
        ), 2)
        autoAdvanceCheck = LocalizedCheckBox(activity).apply {
            text = "音符入力後に次の位置へ自動送り"
            textSize = 14f
            isChecked = autoAdvanceNotes
            setOnCheckedChangeListener { _, enabled ->
                if (selectionRepeat != null) {
                    if (isChecked != autoAdvanceNotes) isChecked = autoAdvanceNotes
                    return@setOnCheckedChangeListener
                }
                autoAdvanceNotes = enabled
                activity.getSharedPreferences("utamaru_editor_settings", Context.MODE_PRIVATE)
                    .edit().putBoolean("auto_advance_notes", enabled).apply()
            }
        }
        append(root, autoAdvanceCheck, 4)
        // The 12 chromatic pitches keep their standard score notation but gain
        // Japanese solfege labels for easier recognition. Four columns prevent
        // the longer labels (e.g., F(ファ)#) from clipping on narrow phones.
        fun pitchButton(name: String, japanese: String): Button =
            repeatEditButton("${name.removeSuffix("#")}($japanese)${if (name.endsWith("#")) "#" else ""}") {
                choosePitch(name)
            }.apply {
                textSize = 12f
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(1), 0, dp(1), 0)
            }
        // Higher pitch groups appear above lower ones, as on the staff.
        // Within each row, pitches still ascend from left to right.
        append(root, row(
            pitchButton("G#", "ソ"), pitchButton("A", "ラ"),
            pitchButton("A#", "ラ"), pitchButton("B", "シ"), height = 42
        ), 8)
        append(root, row(
            pitchButton("E", "ミ"), pitchButton("F", "ファ"),
            pitchButton("F#", "ファ"), pitchButton("G", "ソ"), height = 42
        ), 2)
        append(root, row(
            pitchButton("C", "ド"), pitchButton("C#", "ド"),
            pitchButton("D", "レ"), pitchButton("D#", "レ"), height = 42
        ), 2)

        append(root, label("※ 履歴は30まで。音符の配置・ドラッグ・休符への変更は自動で履歴を作りません。", 11f, muted), 9)

        // Full-screen score editor. The system status/navigation bars stay visible;
        // only the content below the fixed toolbar scrolls vertically.
        editorScrolling = ScrollView(activity).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = true
            addView(controlsRoot)
        }
        val surfaceColor = colors.surface
        val surface = ExpandedSliderTouchSurface(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surfaceColor)
            // Explicit insets are required when targeting Android 15/16 edge-to-edge.
            // Do not hide the status bar or place the editor buttons under system gestures.
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        val toolbar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            setPadding(dp(5), dp(4), dp(5), dp(4))
            setBackgroundColor(colors.toolbar)
        }
        undoButton = button("↶ やり直し") { undo() }.apply {
            // Keep the history count on the first line even at the 30-entry limit.
            // Auto-size covers larger system fonts without changing toolbar layout.
            setSingleLine(true)
            maxLines = 1
            setPadding(dp(2), 0, dp(2), 0)
            setAutoSizeTextTypeUniformWithConfiguration(
                10, 13, 1, android.util.TypedValue.COMPLEX_UNIT_SP
            )
        }
        // Split the available width evenly with the checkpoint button; the
        // undo-history count is still auto-sized for narrow screens.
        toolbar.addView(undoButton, LinearLayout.LayoutParams(0, dp(44), 1f))
        checkpointButton = button("↰一時保存") { saveCheckpoint() }.apply {
            // Reuse the old title's free space, keeping the toolbar's other
            // buttons at their original widths. Only this label auto-shrinks.
            setSingleLine(true)
            maxLines = 1
            textSize = 14f
            setAutoSizeTextTypeUniformWithConfiguration(
                9, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP
            )
            contentDescription = UiLanguage.text(activity, "現在の楽譜をやり直し履歴に一時保存")
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(2), 0, dp(2), 0)
        }
        toolbar.addView(checkpointButton, LinearLayout.LayoutParams(0, dp(44), 1f))
        backButton = button("戻る") { dialog.dismiss() }.apply {
            setSingleLine(true)
            maxLines = 1
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(2), 0, dp(2), 0)
            setAutoSizeTextTypeUniformWithConfiguration(
                9, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP
            )
        }
        gameResultLabel = TextView(activity).apply {
            text = ""
            textSize = 32f
            setTextColor(ink)
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setSingleLine(true)
            maxLines = 1
            setHorizontallyScrolling(false)
            setAutoSizeTextTypeUniformWithConfiguration(
                10, 32, 1, android.util.TypedValue.COMPLEX_UNIT_SP
            )
            visibility = View.GONE
        }
        toolbar.addView(gameResultLabel, LinearLayout.LayoutParams(0, dp(44), 1f))
        styleNavigationButton(backButton)
        toolbar.addView(backButton, LinearLayout.LayoutParams(dp(52), dp(44)))
        applyButton = button("変更を反映") {
            try {
                val text = model.toScoreText()
                ScoreParser.parse(text) // Same validator as playback.
                // Only explicit Apply commits the per-media session. The microphone
                // recording is a temporary cache clip, not a reloadable library file.
                editorMedia?.takeUnless { it.file.volume == "recording" || it.file.key == missingEditorKey }?.let { clip ->
                    mediaScoreStore.save(clip.file.key, text, editorBpm, mediaOffsetMs, mediaPositionLocked)
                    notifyMediaSaved(clip.file)
                }
                onSave(text, editorBpm)
                appliedToMain = true
                dialog.dismiss()
            } catch (e: Exception) { errorToast(e) }
        }.apply {
            setSingleLine(true)
            maxLines = 1
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(2), 0, dp(2), 0)
            setAutoSizeTextTypeUniformWithConfiguration(
                9, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP
            )
        }
        styleNavigationButton(applyButton)
        toolbar.addView(applyButton, LinearLayout.LayoutParams(dp(94), dp(44)))
        surface.addView(toolbar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        surface.addView(pinnedScore, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        surface.addView(editorScrolling, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        // Catch horizontal swipes all the way up to the toolbar's lower edge.
        // The staff, navigator and toolbar keep their original measured sizes.
        surface.registerScoreSwipeRegion(pinnedScore, timeline)
        // Only the score navigator keeps its invisible expanded hit zone.
        // BPM uses its own native 48dp view; never forward touches from other rows.
        surface.registerSlider(scoreScrollbar, allowAbove = true)

        dialog = object : Dialog(activity, if (UiTheme.isDark(activity))
            R.style.AppThemeDark else R.style.AppTheme) {
            @Suppress("DEPRECATION")
            override fun onBackPressed() {
                // Legacy Back (Android 12, or a device using key-based Back).
                // Android 13+ also uses the window's OnBackInvokedDispatcher.
                if (selectionRepeat != null) return
                if (mediaRangeSelection != null) { finishMediaRangeSelection(); return }
                if (gameMode) returnToEditingFromSystemBack() else super.onBackPressed()
            }
        }
        editorSurface = surface
        dialog.setContentView(surface)
        dialog.setOnDismissListener {
            // Persist edits even on Back / Apply without an intervening Play.
            saveCurrentGameBgm()
            trainingOutput.stop()
            cancelKeyPreparation()
            keyCache.clear()
            closed = true
            if (::gameBgaView.isInitialized) gameBgaView.prepareVideo(null)
            mediaRemove()
            returnToEditingAfterGameStop = false
            updateGameSystemBack()
            gameBgmRequest++
            gameBgmDialog?.dismiss(); gameBgmDialog = null
            clearGameResult()
            stopRecording()
            stopPlayback()
            // Closing the dialog (toolbar Back or system Back in editing mode)
            // leaves the main screen untouched.
            // Keep an exact draft in the undo stack only if the note/rest text
            // actually changed. No duplicate entry for a read-only visit or BPM-only edit.
            if (!appliedToMain && ScoreParser.serialize(model.notes()) != initiallyDisplayedScore) {
                remember(snapshot())
            }
            // A successful "変更を反映" changes the score on the main screen;
            // otherwise it stays at the source score and BPM from entry.
            onHistorySaved(HistoryCarry(
                mainScoreText = if (appliedToMain) ScoreParser.serialize(model.notes()) else enteringScoreText,
                mainBpm = if (appliedToMain) editorBpm else enteringBpm,
                undoStates = undoHistory.toList()
            ))
            preview.close()
        }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(surfaceColor))
            addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            statusBarColor = surfaceColor
            navigationBarColor = surfaceColor
            @Suppress("DEPRECATION")
            decorView.systemUiVisibility = if (UiTheme.isDark(activity)) 0 else
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            setDecorFitsSystemWindows(false)
        }
        setLandscape(landscape)
        syncSelection()
        updateUndoButton()
        dialog.show()
        trainingOutput.start()
        mediaUpdateUi()
        // Set *after* show(): ordinary AlertDialog window width/height caps no longer apply.
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        updateScrollbar()
    }

    private fun errorToast(e: Exception) {
        Toast.makeText(activity, UiLanguage.text(activity, e.message ?: "編集できませんでした"), Toast.LENGTH_SHORT).show()
    }
}

/** Grand-staff renderer with piano-roll note rectangles. */
private class StaffScoreView(
    activity: Activity,
    private val model: ScoreEditorModel,
    private val selectedBeat: () -> Int,
    private val playbackPosition: () -> Double?,
    private val gridSlots: () -> Int,
    private val editingEnabled: () -> Boolean,
    private val rangeSelecting: () -> Boolean,
    private val rangeHighlight: () -> IntRange?,
    private val trainingKey: () -> Int,
    private val gamePitchTrace: () -> List<StaffGamePitchSpan>,
    private val onBeat: (Int) -> Unit,
    private val onStaffNote: (Int, Int, Int) -> Unit,
    private val onHorizontalPan: (Int) -> Unit
) : View(activity) {
    private val density = resources.displayMetrics.density
    private val scaled = resources.displayMetrics.scaledDensity
    private fun d(v: Float) = v * density
    private val labelWidth = d(34f)
    // Literal screen pixels: every editing cursor is 80 px wide.
    val beatWidth: Int get() = 80 / gridSlots()
    // Preserve true ledger-line note positions across C1..B6 and the existing
    // 12 x 8.2dp noteheads / 8.5dp staff spacing, but trim unused vertical padding.
    // Reclaim vertical screen space for the editing controls. Move both staves
    // slightly upward; keep enough headroom for B6, and room below C1 for labels.
    private val scoreHeight = d(236f).toInt()
    private var fitHeight = false
    private val verticalScale: Float get() = if (fitHeight && height > 0)
        (height.toFloat() / scoreHeight).coerceAtMost(1f) else 1f
    private fun logicalY(y: Float): Float = y / verticalScale

    fun setFitHeight(enabled: Boolean) {
        if (fitHeight == enabled) return
        fitHeight = enabled
        layoutParams = layoutParams.apply {
            height = if (enabled) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
        }
        requestLayout()
        invalidate()
    }
    private var displayedKey = 0
    private val shiftedNotes = HashMap<ScoreNote, ScoreNote>()
    private fun displayedNote(beat: Int): ScoreNote {
        val original=model.noteAt(beat)
        if (displayedKey==0) return original
        return shiftedNotes.getOrPut(original) { TrainingTranspose.note(original,displayedKey) }
    }
    private val trebleTop get() = d(77f + displayedKey*2.48f)
    private val staffGap = d(8.5f)
    private val bottomTreble get() = trebleTop + 4 * staffGap
    // E4 on the treble bottom line -> D4 -> C4 -> B3 -> A3 on the bass top line.
    // Two staff gaps between these lines make the transition continuous, with
    // one half-line gap per diatonic step across the treble/bass boundary.
    private val bassTop get() = bottomTreble + 2 * staffGap
    private val bottomBass get() = bassTop + 4 * staffGap
    private val colors = UiTheme.palette(activity)
    private val ink = colors.ink
    private val blue = colors.accent
    // Both out-of-range drag directions use the same red warning.
    private val red = Color.rgb(208, 49, 63)
    private val gray = colors.secondaryInk
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    // Actual numeral ink bounds, not font ascent (which includes blank space).
    private val numberBaseline = Paint(Paint.ANTI_ALIAS_FLAG).run {
        textSize = 9f * scaled
        typeface = Typeface.DEFAULT
        val bounds = Rect()
        getTextBounds("0123456789", 0, 10, bounds)
        d(1f) - bounds.top
    }
    private val naturalPositions = intArrayOf(0, 0, 1, 1, 2, 3, 3, 4, 4, 5, 5, 6)
    private var downX = 0f
    private var downY = 0f
    private var lastRawX = 0f
    private var downBeat = -1
    private var downSlot = -1
    private var dragStartMidi = -1
    // Drag previews beyond the supported C1..B6 range are shown in warning colors.
    // Never save unsupported C0 / C7 notes: only the in-range boundary pitch is stored.
    private var overflowDirection = 0  // +1 = above B6, -1 = below C1 (both red)
    private var overflowBeat = -1
    private val chromaticStep = d(11f) // One semitone per 11dp of vertical movement.
    // 0 = undecided, 1 = vertical note movement, 2 = horizontal score panning
    private var gestureMode = 0
    private val touchSlop = d(8f)

    fun beatLeft(beat: Int): Int = (labelWidth + beat * beatWidth).toInt()
    fun playheadX(slot: Double): Int = (beatLeft(0) + slot * beatWidth).roundToInt()
    fun judgmentBarTop(): Float = (numberBaseline + d(5f)) * verticalScale
    fun judgmentBarBottom(): Float = (scoreHeight - d(10f)) * verticalScale
    fun gamePitchViewportY(hz: Double): Float = staffGamePitchY(hz, ::midiY) * verticalScale
    // Only the idle/review scrollable score has BGM lead-in space. The
    // playback path draws the original coordinates against the capture clock.
    var gameLeadPixels: Int = 0
        private set
    fun updateGameLeadPixels(pixels: Int): Boolean {
        val next = pixels.coerceAtLeast(0)
        if (gameLeadPixels == next) return false
        gameLeadPixels = next
        refresh()
        return true
    }
    private var mediaDisplaySlots=0
    fun updateMediaDisplaySlots(slots:Int) { if(mediaDisplaySlots!=slots){mediaDisplaySlots=slots;refresh()} }
    // The shared timeline must still reach the end of the media for alignment.
    // Only the real score model defines the staff, bar numbers and repeat sign.
    private fun timelineSlots() = maxOf(model.size, mediaDisplaySlots)
    fun scoreRight(): Int = gameLeadPixels + beatLeft(timelineSlots()) + d(17f).toInt()
    fun refresh() { requestLayout(); invalidate() }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val measuredHeight = if (!fitHeight || MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED)
            scoreHeight else MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(scoreRight() + d(2f).toInt(), measuredHeight)
    }
    private fun line(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, color: Int, thickness: Float) {
        paint.style = Paint.Style.STROKE
        paint.color = color
        paint.strokeWidth = d(thickness)
        c.drawLine(x1, y1, x2, y2, paint)
        paint.style = Paint.Style.FILL
    }
    private fun text(c: Canvas, s: String, x: Float, y: Float, sp: Float, color: Int, bold: Boolean = false) {
        paint.style = Paint.Style.FILL
        paint.color = color
        paint.textSize = sp * scaled
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        c.drawText(s, x, y, paint)
    }
    private fun rect(c: Canvas, left: Float, top: Float, right: Float, bottom: Float, color: Int) {
        paint.style = Paint.Style.FILL
        paint.shader = null
        paint.color = color
        c.drawRect(left, top, right, bottom, paint)
    }

    /** Label the first sixteenth slot of each editing column, using the original style. */
    private fun drawPitchLabel(c: Canvas, left: Float, note: ScoreNote, selected: Boolean, slots: Int) {
        if (note.frequency == null) return
        val columnWidth = (beatWidth * slots).toFloat()
        paint.style = Paint.Style.FILL
        paint.color = if (selected) blue else gray
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        paint.textSize = 9f * scaled
        // The cursor is 80 physical pixels, so large system fonts may need fitting.
        val available = (columnWidth - d(2f)).coerceAtLeast(1f)
        val measured = paint.measureText(note.label)
        if (measured > available) paint.textSize *= available / measured
        c.drawText(note.label, left + columnWidth / 2f, scoreHeight - d(10f), paint)
    }

    /** Actual notehead position over the full C1..B6 range. */
    private fun noteY(note: ScoreNote): Float? {
        val hz = note.frequency ?: return null
        val midi = (69 + 12 * kotlin.math.log2(hz / 440.0)).roundToInt()
        return midiY(midi)
    }

    private fun midiY(midi: Int): Float {
        val octave = midi / 12 - 1
        val name = naturalPositions[Math.floorMod(midi, 12)]
        val bass = octave <= 3
        val reference = if (bass) 2 * 7 + 4 else 4 * 7 + 2
        return (if (bass) bottomBass else bottomTreble) -
            ((octave * 7 + name) - reference) * (staffGap / 2f)
    }

    private fun drawNote(c: Canvas, left: Float, note: ScoreNote, overflow: Int) {
        if (note.frequency == null) return
        val midi = (69 + 12 * kotlin.math.log2(note.frequency / 440.0)).roundToInt()
        val pc = Math.floorMod(midi, 12)
        val black = pc == 1 || pc == 3 || pc == 6 || pc == 8 || pc == 10
        // Flats use their enharmonic sharp position, so a red rectangle is unambiguous.
        val octave = midi / 12 - 1
        val baseIndex = naturalPositions[pc]
        val bass = octave <= 3
        val bottom = if (bass) bottomBass else bottomTreble
        val reference = if (bass) 2 * 7 + 4 else 4 * 7 + 2
        val y = bottom - ((octave * 7 + baseIndex) - reference) * (staffGap / 2f)
        val right = left + beatWidth
        var ledger = bottom + staffGap
        while (ledger <= y + d(1f)) {
            line(c, left - d(2f), ledger, right + d(2f), ledger, ink, 1f)
            ledger += staffGap
        }
        ledger = bottom - 5 * staffGap
        while (ledger >= y - d(1f)) {
            line(c, left - d(2f), ledger, right + d(2f), ledger, ink, 1f)
            ledger -= staffGap
        }
        rect(c, left, y - d(4.1f), right, y + d(4.1f), if (black || overflow != 0) red else ink)
    }

    /** Render the same score in viewport coordinates, even outside its normal scroll range. */
    fun drawGameFrame(canvas: Canvas, translation: Float, transparentBackground: Boolean = false) {
        val save = canvas.save()
        if (!transparentBackground) canvas.drawColor(colors.staffBackground)
        canvas.translate(translation, 0f)
        drawStaff(canvas, gameFrame = true)
        canvas.restoreToCount(save)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(colors.staffBackground)
        if (gameLeadPixels == 0) {
            drawStaff(canvas, gameFrame = false)
        } else {
            val save = canvas.save()
            canvas.translate(gameLeadPixels.toFloat(), 0f)
            drawStaff(canvas, gameFrame = false)
            canvas.restoreToCount(save)
        }
    }

    private fun drawGameTrace(canvas: Canvas, clip: Rect) {
        val trace = gamePitchTrace()
        if (trace.isEmpty()) return
        val firstSlot = (clip.left - beatLeft(0)).toDouble() / beatWidth
        val lastSlot = (clip.right - beatLeft(0)).toDouble() / beatWidth
        // Binary search because an entire completed play may contain many pitch segments.
        var lo = 0
        var hi = trace.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (trace[mid].endSlot <= firstSlot) lo = mid + 1 else hi = mid
        }
        for (i in lo until trace.size) {
            val span = trace[i]
            if (span.startSlot >= lastSlot) break
            val left = (beatLeft(0) + span.startSlot * beatWidth).toFloat()
            val right = (beatLeft(0) + span.endSlot * beatWidth).toFloat()
            val y = staffGamePitchY(span.hz, ::midiY)
            val color = if (span.matchesTarget) Color.rgb(0, 200, 83) else Color.rgb(128, 128, 128)
            // The staff canvas is vertically scaled in landscape. Compensate so
            // horizontal traces remain seven physical pixels thick in either orientation.
            val halfHeight = 3.5f / verticalScale
            rect(canvas, left, y - halfHeight, right, y + halfHeight, color)
            // Join consecutive voiced estimates without inventing pitch samples.
            // Never bridge an unvoiced interval. The vertical step has the new
            // sample's colour; it contributes no horizontal scoring time.
            if (i > 0) {
                val previous = trace[i - 1]
                if (abs(previous.endSlot - span.startSlot) < 1e-8) {
                    val previousY = staffGamePitchY(previous.hz, ::midiY)
                    if (previousY != y) rect(canvas, left - 3.5f, minOf(previousY, y),
                        left + 3.5f, maxOf(previousY, y), color)
                }
            }
        }
    }

    private fun drawGridLine(canvas: Canvas, x: Float, top: Float, slot: Int) {
        val quarter = gridSlots() == 1 && slot % ScoreParser.SLOTS_PER_QUARTER == 0
        line(canvas, x, top, x, scoreHeight - d(10f), colors.track, if (quarter) 0.85f else 0.5f)
    }

    private fun drawStaff(canvas: Canvas, gameFrame: Boolean) {
        val key=trainingKey()
        if(key!=displayedKey) { displayedKey=key; shiftedNotes.clear() }
        val saveCount = canvas.save()
        canvas.scale(1f, verticalScale)
        val cols = model.size
        val selected = selectedBeat()
        val playhead = playbackPosition()
        val showEditingCursor = editingEnabled() && playhead == null
        val rangeMode = rangeSelecting()
        val highlighted = if (rangeMode) rangeHighlight() else null
        val cursorTop = numberBaseline + d(5f)
        val gridTop = numberBaseline + d(11f)
        // HorizontalScrollView exposes only a small clip of the potentially 16384-slot
        // score. Restrict all per-beat drawing to that clip so editor redraw remains
        // proportional to the viewport rather than the complete song length.
        val clip = canvas.clipBounds
        // Extend the same note-width grid backwards from score zero. In the
        // idle/review view, restrict it to the actual BGM lead-in (excluding
        // the left label margin). During play, use the signed viewport clip.
        // Draw only visible lines and leave beat zero to the existing loop.
        if (gameFrame || gameLeadPixels > 0) {
            val origin = beatLeft(0)
            val spacing = beatWidth * gridSlots()
            val left = if (gameFrame) clip.left else maxOf(clip.left, origin - gameLeadPixels)
            val right = minOf(clip.right, origin - 1)
            if (left <= right) {
                var x = origin - Math.floorDiv(origin - left, spacing) * spacing
                while (x <= right) {
                    drawGridLine(canvas, x.toFloat(), gridTop, (x - origin) / beatWidth)
                    x += spacing
                }
            }
        }
        val firstVisible = ((clip.left - labelWidth) / beatWidth).toInt().coerceIn(0, cols)
        val lastVisible = (((clip.right - labelWidth) / beatWidth).toInt() + 2)
            .coerceIn(firstVisible, cols)
        for (beat in firstVisible until lastVisible) {
            val left = beatLeft(beat).toFloat()
            val cursor = (selected / gridSlots()) * gridSlots()
            if (showEditingCursor && (if (rangeMode) highlighted?.contains(beat) == true
                    else beat in cursor until cursor + gridSlots())) {
                rect(canvas, left, cursorTop, left + beatWidth, scoreHeight - d(10f), colors.selection)
                if (rangeMode) rect(canvas, left, cursorTop, left + beatWidth, scoreHeight - d(10f),
                    Color.argb(48, Color.red(blue), Color.green(blue), Color.blue(blue)))
            }
            if (beat % 16 == 0) text(canvas, "${beat / 16 + 1}", left + d(9f), numberBaseline, 9f, gray)
            if (beat % gridSlots() == 0) {
                drawGridLine(canvas, left, gridTop, beat)
            }
            if (beat > 0 && beat % 16 == 0) {
                val barX = left
                line(canvas, barX, trebleTop, barX, bottomTreble, gray, 1.35f)
                line(canvas, barX, bassTop, barX, bottomBass, gray, 1.35f)
            }
        }
        val staffLeft = if (gameFrame) clip.left.toFloat() else max(d(6f), clip.left.toFloat())
        val staffRight = if (gameFrame) clip.right.toFloat() else
            minOf(beatLeft(cols).toFloat() + d(8f), clip.right.toFloat())
        if (staffLeft < staffRight) {
            for (row in 0..4) {
                line(canvas, staffLeft, trebleTop + row * staffGap, staffRight, trebleTop + row * staffGap, ink, 0.85f)
                line(canvas, staffLeft, bassTop + row * staffGap, staffRight, bassTop + row * staffGap, ink, 0.85f)
            }
        }
        // End-repeat barline (repeat from the beginning): two dots + thin/thick lines.
        // Space is reserved after the last note so the repeat sign isn't clipped.
        val endX = beatLeft(cols).toFloat() + d(8f)
        if (endX + d(2f) >= clip.left && endX - d(14f) <= clip.right) {
            val thinX = endX - d(5f)
            for ((top, bottom) in arrayOf(trebleTop to bottomTreble, bassTop to bottomBass)) {
                line(canvas, thinX, top, thinX, bottom, ink, 1.1f)
                line(canvas, endX, top, endX, bottom, ink, 3.2f)
                paint.style = Paint.Style.FILL
                paint.color = ink
                val dotX = thinX - d(5.5f)
                canvas.drawCircle(dotX, top + staffGap * 1.5f, d(1.7f), paint)
                canvas.drawCircle(dotX, top + staffGap * 2.5f, d(1.7f), paint)
            }
        }
        // Clef labels exist only at the start of the scrollable score.
        if (clip.left <= d(45f)) {
            text(canvas, "𝄞", d(16f), trebleTop + 3 * staffGap, 32f, ink)
            text(canvas, "𝄢", d(16f), bassTop + 3 * staffGap, 28f, ink)
            text(canvas, "4", d(31f), trebleTop + 1.5f * staffGap, 12f, ink)
            text(canvas, "4", d(31f), trebleTop + 3.3f * staffGap, 12f, ink)
        }
        for (beat in firstVisible until minOf(lastVisible, model.size)) {
            val x = beatLeft(beat).toFloat()
            val warning = if (overflowBeat >= 0 && beat in overflowBeat until overflowBeat + gridSlots()) overflowDirection else 0
            drawNote(canvas, x, displayedNote(beat), warning)
        }
        // Labels follow the editing grid; the note rectangles above still show every slot.
        // Include the leading column when the viewport begins partway through it.
        val slots = gridSlots()
        val firstLabel = (firstVisible / slots) * slots
        val selectedColumn = (selected / slots) * slots
        for (beat in firstLabel until minOf(lastVisible, model.size) step slots) {
            drawPitchLabel(canvas, beatLeft(beat).toFloat(), displayedNote(beat),
                showEditingCursor && (if (rangeMode) highlighted?.contains(beat) == true else beat == selectedColumn), slots)
        }
        drawGameTrace(canvas, clip)
        // Editing playback follows the audio clock. The game's fixed viewport
        // bar is drawn separately by GameScoreViewport.
        if (playhead != null && playhead >= -gameLeadPixels.toDouble()/beatWidth && playhead < cols) {
            val x = playheadX(playhead).toFloat() - 1f
            if (x + 3f >= clip.left && x <= clip.right) {
                rect(canvas, x, cursorTop, x + 3f, scoreHeight - d(10f), blue)
            }
        }
        canvas.restoreToCount(saveCount)
    }

    private fun pitchAt(y: Float): Pair<Int, Int>? {
        val bass = y > (bottomTreble + bassTop) / 2f
        val bottom = if (bass) bottomBass else bottomTreble
        val ref = if (bass) 2 * 7 + 4 else 4 * 7 + 2
        val diatonicIndex = ref + ((bottom - y) / (staffGap / 2f)).roundToInt()
        val octave = Math.floorDiv(diatonicIndex, 7)
        if (octave !in 1..6) return null
        val nameIndex = Math.floorMod(diatonicIndex, 7)
        val semitones = intArrayOf(0, 2, 4, 5, 7, 9, 11)
        return semitones[nameIndex] to octave
    }

    private fun beatAt(x: Float): Int = (((x - labelWidth) / beatWidth).toInt() / gridSlots()) * gridSlots()

    /** Translate vertical drag into semitone changes, not diatonic steps. */
    private fun moveNote(y: Float) {
        if (!editingEnabled() || rangeSelecting() || downBeat !in 0 until model.size || dragStartMidi < 0) return
        val offset = ((downY - y) / chromaticStep).roundToInt()
        val attemptedMidi = dragStartMidi + offset
        val nextOverflow = when {
            attemptedMidi > 95 -> 1
            attemptedMidi < 24 -> -1
            else -> 0
        }
        if (overflowDirection != nextOverflow || overflowBeat != downBeat) {
            overflowDirection = nextOverflow
            overflowBeat = downBeat
            invalidate()
        }
        // Inclusive range C1..B6. Integer division maps MIDI 24 to C1.
        val midi = attemptedMidi.coerceIn(24, 95)
        val semitone = Math.floorMod(midi, 12)
        val octave = midi / 12 - 1
        onStaffNote(downBeat, semitone, octave)
    }

    private fun startPitchMidi(beat: Int, touchY: Float): Int {
        val existing = model.noteAt(beat)
        val parts = ScoreEditorModel.pitchParts(existing.label)
        if (parts != null) {
            val naturals = intArrayOf(0, 2, 4, 5, 7, 9, 11)
            return ((parts.third + 1) * 12 + naturals[parts.first] + parts.second)
                .coerceIn(24, 95)
        }
        // Dragging an empty beat starts from the natural note nearest touch-down.
        val pitch = pitchAt(touchY) ?: return -1
        return ((pitch.second + 1) * 12 + pitch.first).coerceIn(24, 95)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || !editingEnabled()) return false
        val y = logicalY(event.y)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = y
                lastRawX = event.rawX
                val scoreX=event.x-gameLeadPixels
                downSlot = if (scoreX >= labelWidth) ((scoreX - labelWidth) / beatWidth).toInt() else -1
                downBeat = if (downSlot in 0 until model.size) beatAt(scoreX) else -1
                gestureMode = 0
                dragStartMidi = if (editingEnabled() && !rangeSelecting() && downBeat in 0 until model.size) {
                    startPitchMidi(downSlot, downY)
                } else -1
                overflowDirection = 0
                overflowBeat = -1
                // Keep the outer vertical ScrollView from stealing a note drag.
                // Horizontal panning is implemented here for the long score.
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount != 1) return true
                if (gestureMode == 0) {
                    val dx = event.rawX - lastRawX
                    val dy = (y - downY) * verticalScale
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                        gestureMode = if (abs(dx) > abs(dy) * 1.3f) 2 else 1
                    }
                }
                when (gestureMode) {
                    1 -> moveNote(y)
                    2 -> onHorizontalPan((lastRawX - event.rawX).roundToInt())
                }
                lastRawX = event.rawX
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (gestureMode == 0 && downBeat in 0 until model.size) {
                    if (rangeSelecting()) {
                        // The existing upper/lower edge cursor gesture selects boundaries.
                        if (y <= d(32f) || y >= scoreHeight - d(18f)) onBeat(downBeat)
                    } else if (y > d(32f) && y < scoreHeight - d(18f)) {
                        val existingY = noteY(model.noteAt(downSlot))
                        if (existingY != null && abs(y - existingY) < d(10f)) {
                            onBeat(downBeat)
                        } else {
                            val pitch = pitchAt(y)
                            if (pitch != null) onStaffNote(downBeat, pitch.first, pitch.second)
                            else onBeat(downBeat)
                        }
                    } else onBeat(downBeat)
                } else if (gestureMode == 1 && downBeat in 0 until model.size) {
                    moveNote(y)
                }
                parent?.requestDisallowInterceptTouchEvent(false)
                if (gestureMode == 0) performClick()
                gestureMode = 0
                overflowDirection = 0
                overflowBeat = -1
                invalidate()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                gestureMode = 0
                overflowDirection = 0
                overflowBeat = -1
                invalidate()
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return true
    }
    override fun performClick(): Boolean { super.performClick(); return true }
}
