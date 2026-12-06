package org.example.voicepitchlooper

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.app.AlertDialog
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.SeekBar
import android.text.InputType
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Compact grand-staff editor. The internal slot is a sixteenth note; the editing grid is selectable.
 *
 * The complete C1..B6 range uses true ledger-line positions. The staff gap and
 * notehead dimensions stay unchanged while the viewport is compact.
 */
class PianoRollEditor(
    private val activity: MainActivity,
    source: List<ScoreNote>,
    initialBpm: Int,
    private val onSave: (String, Int) -> Unit,
    carriedHistory: HistoryCarry? = null,
    private val onHistorySaved: (HistoryCarry) -> Unit
) {
    private val model = ScoreEditorModel(source).apply { ensureAtLeastBeats(ScoreParser.SLOTS_PER_BAR) }
    private var editorBpm = initialBpm.coerceIn(ScoreParser.MIN_BPM, ScoreParser.MAX_BPM)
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
        val notes: List<ScoreNote>, val bpm: Int, val beat: Int, val octave: Int
    )
    /** A carried undo stack is valid only for the main screen score it came from. */
    data class HistoryCarry(
        val mainScoreText: String,
        val mainBpm: Int,
        val undoStates: List<EditorSnapshot>
    )
    private val undoHistory = java.util.ArrayDeque<EditorSnapshot>()
    private val maxUndoLevels = 30
    private val enteringScoreText = ScoreParser.serialize(source)
    private val enteringBpm = initialBpm.coerceIn(ScoreParser.MIN_BPM, ScoreParser.MAX_BPM)
    private val initiallyDisplayedScore = ScoreParser.serialize(model.notes())
    private var appliedToMain = false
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
            val left = scoreView.beatLeft(selected)
            val fractional = (timeBeats - timeBeats.toInt()) * scoreView.beatWidth * gridSlots
            timeline.scrollTo((left + fractional.toInt() - timeline.width / 3).coerceAtLeast(0), 0)
            handler.postDelayed(this, 40L)
        }
    }
    private var recordStartBeat = 0
    private var closed = false

    private val preview = NotePreviewPlayer(activity)
    private var selected = 0
    private var gridSlots = 4
    private val gridButtons = mutableListOf<Button>()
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
    // Sample the presented audio position on the display's animation frame,
    // not on a separate 40 ms timer that can miss the next traversal.
    // Do not predict audio ahead of its reported playback position.
    private val playbackUiStep = object : Runnable {
        override fun run() {
            if (!playbackRunning || closed) return
            val position = preview.currentScorePosition()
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
            playFromStartButton.text = if (playbackRunning && playingFromStart == true)
                "■ 再生停止" else "▶最初から再生"
        }
        if (::playFromCurrentButton.isInitialized) {
            playFromCurrentButton.text = if (playbackRunning && playingFromStart == false)
                "■ 再生停止" else "▶選択位置から再生"
        }
    }

    private fun stopPlayback() {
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
        if (playbackRunning) stopPlayback()
        if (closed || countInActive || recorder != null) return
        val startBeat = if (fromStart) 0 else selected
        selected = startBeat
        playbackRunning = true
        playingFromStart = fromStart
        playbackSlot = startBeat.toDouble()
        syncSelection()
        followPlayback()
        updatePlaybackButtons()
        // Establish the start bar and viewport before submitting score audio.
        preview.startScore(model.notes(), editorBpm, startBeat)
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
    private fun button(value: String, f: () -> Unit) = LocalizedButton(activity).apply {
        text = value; isAllCaps = false; setOnClickListener { f() }
        editButtons.add(this)
    }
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

        // allowAbove=false for BPM: the -1/+1 and numeric input controls are just above it.
        fun registerSlider(slider: SeekBar, allowAbove: Boolean) {
            sliders.add(slider to allowAbove)
        }

        private fun beginScoreSwipeIfInside(event: MotionEvent) {
            scoreSwipeCandidate = false
            scoreSwipeActive = false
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

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                forwardedSlider = null
                beginScoreSwipeIfInside(event)
                val surfacePosition = IntArray(2)
                getLocationOnScreen(surfacePosition)
                val touchX = (surfacePosition[0] + event.x).toInt()
                val touchY = (surfacePosition[1] + event.y).toInt()
                for ((slider, allowAbove) in sliders) {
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
                    // Avoid responding for a BPM slider outside its scrolled viewport.
                    if (slider === tempoBar) {
                        val viewport = Rect()
                        if (!editorScrolling.getGlobalVisibleRect(viewport) ||
                            !hit.intersect(viewport)) continue
                    }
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
            undoButton.isEnabled = undoHistory.isNotEmpty() && recorder == null && !countInActive
            undoButton.text = if (undoHistory.isEmpty()) "↶ やり直し" else "↶ やり直し (${undoHistory.size})"
        }
        if (::checkpointButton.isInitialized) {
            checkpointButton.isEnabled = recorder == null && !countInActive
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
        stopPlayback()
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
        stopPlayback()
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
    private fun updateTempo(value: Int) {
        val next = value.coerceIn(ScoreParser.MIN_BPM, ScoreParser.MAX_BPM)
        if (editorBpm != next) stopPlayback()
        editorBpm = next
        if (::tempoLabel.isInitialized) tempoLabel.text = "${editorBpm} BPM  （タップで数値入力）"
        if (::tempoBar.isInitialized && tempoBar.progress != editorBpm - ScoreParser.MIN_BPM)
            tempoBar.progress = editorBpm - ScoreParser.MIN_BPM
    }

    private fun askExactTempo() {
        val field = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
            setText(editorBpm.toString())
            setSelectAllOnFocus(true)
        }
        AlertDialog.Builder(activity)
            .setTitle(UiLanguage.text(activity, "楽譜のテンポ（10～200 BPM）"))
            .setView(field)
            .setNegativeButton(UiLanguage.text(activity, "キャンセル"), null)
            .setPositiveButton(UiLanguage.text(activity, "設定")) { _, _ ->
                val number = field.text.toString().toIntOrNull()
                if (number == null || number !in ScoreParser.MIN_BPM..ScoreParser.MAX_BPM)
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
            recordButton.text = if (capturing && activeRecordButton === recordButton)
                "■ 録音を停止" else "● 先頭から録音"
        }
        if (::recordFromSelectionButton.isInitialized) {
            recordFromSelectionButton.text = if (capturing && activeRecordButton === recordFromSelectionButton)
                "■ 録音を停止" else "● 選択位置から録音"
        }
        if (!capturing) activeRecordButton = null
    }

    private fun beginCountdown(startBeat: Int, sourceButton: Button) {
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
            onCount = { remaining ->
                if (!closed && countInActive && token == countdownToken) {
                    countdownDisplay.text = remaining.toString()
                    countdownDisplay.visibility = View.VISIBLE
                    recordingStatus.text = "録音開始まで $remaining カウント（${editorBpm} BPM）"
                }
            },
            onFinished = { failure ->
                if (!closed && countInActive && token == countdownToken) {
                    countdownPlayer = null
                    countInActive = false
                    countdownDisplay.visibility = View.GONE
                    if (failure == null) {
                        startMicrophoneCapture()
                    } else {
                        setCaptureUi(false)
                        recordingStatus.text = "カウント音を再生できません: $failure"
                        Toast.makeText(activity, UiLanguage.text(activity, "録音を開始しませんでした: $failure"), Toast.LENGTH_LONG).show()
                    }
                }
            }
        ).also { it.start() }
    }

    private fun startMicrophoneCapture() {
        if (closed) return
        val start = recordStartBeat
        val capture = MelodyRecorder(
            bpm = editorBpm,
            maxBeats = (ScoreParser.MAX_BEATS - start) / gridSlots,
            slotsPerCapture = gridSlots,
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
                        recordingStatus.text = "録音中：第${target / 16 + 1}小節・${target % 16 + 1}番目の十六分音符位置を記録（${editorBpm} BPM）"
                    }
                }
            },
            onDone = { message ->
                activity.runOnUiThread {
                    if (closed) return@runOnUiThread
                    // The last completed beat has been posted before this callback.
                    recorder = null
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
        capture.start()
        handler.post(recordUiStep)
    }

    private var captureRef: MelodyRecorder? = null

    private fun toggleRecording(fromStart: Boolean) {
        if (countInActive || recorder != null) { stopRecording(); return }
        if (playbackRunning) stopPlayback()
        val startBeat = if (fromStart) 0 else selected
        val sourceButton = if (fromStart) recordButton else recordFromSelectionButton
        activity.ensureEditorMicrophonePermission {
            if (closed || recorder != null || countInActive) return@ensureEditorMicrophonePermission
            AlertDialog.Builder(activity)
                .setTitle(UiLanguage.text(activity, if (fromStart) "先頭から録音" else "選択位置から録音"))
                .setMessage(
                    UiLanguage.text(activity,
                        "第${startBeat / 16 + 1}小節の${startBeat % 16 + 1}番目の十六分音符位置から録音します。") +
                    UiLanguage.text(activity,
                        "BPMに合わせた音付き8カウント後、選択した音符単位で上書きします。" +
                        "録音していない部分はそのまま残ります。" +
                        "録音内容は「戻す」で取り消せます。")
                )
                .setNegativeButton(UiLanguage.text(activity, "キャンセル"), null)
                .setPositiveButton(UiLanguage.text(activity, "録音開始")) { _, _ -> beginCountdown(startBeat, sourceButton) }
                .show()
        }
    }

    /** Also called by MainActivity.onStop(), so capture never continues in background. */
    fun stopRecording() {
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
        // Keep the pitch/octave guidance to a single line without implying
        // that the number buttons select the pitch C.
        octaveInfo.text = "音階・音域を指定（現在の音域：$editOctave）"
        scoreView.invalidate()
    }

    private fun updateScrollbar() {
        timeline.post {
            if (!::scoreScrollbar.isInitialized) return@post
            val available = (scoreView.scoreRight() - timeline.width).coerceAtLeast(0)
            scoreScrollbar.max = max(1, available)
            scoreScrollbar.isEnabled = available > 0
            scoreScrollbar.progress = timeline.scrollX.coerceIn(0, available)
            updateScrollStatus()
        }
    }

    private var displayedScrollMeasure = -1
    private var displayedScrollMeasureCount = -1
    private fun updateScrollStatus() {
        if (!::scrollStatus.isInitialized) return
        val firstVisibleBeat = ((timeline.scrollX - scoreView.beatLeft(0)) / scoreView.beatWidth).coerceAtLeast(0)
        val lastMeasure = model.size / 16
        val currentMeasure = (firstVisibleBeat / 16 + 1).coerceIn(1, lastMeasure)
        // Avoid repeated text localization, layout and invalidation on every scroll pixel.
        if (currentMeasure != displayedScrollMeasure || lastMeasure != displayedScrollMeasureCount) {
            scrollStatus.text = "譜面の横移動：$currentMeasure / $lastMeasure 小節"
            displayedScrollMeasure = currentMeasure
            displayedScrollMeasureCount = lastMeasure
        }
        val limit = (scoreView.scoreRight() - timeline.width).coerceAtLeast(0)
        val canScrollLeft = timeline.scrollX > 0
        val canScrollRight = timeline.scrollX < limit
        if (::scrollLeftButton.isInitialized && scrollLeftButton.isEnabled != canScrollLeft)
            scrollLeftButton.isEnabled = canScrollLeft
        if (::scrollRightButton.isInitialized && scrollRightButton.isEnabled != canScrollRight)
            scrollRightButton.isEnabled = canScrollRight
    }

    /** Move the visible score by one 4/4 measure without changing the selected beat. */
    private fun scrollByMeasure(direction: Int) {
        val limit = (scoreView.scoreRight() - timeline.width).coerceAtLeast(0)
        val step = scoreView.beatWidth * 16
        val position = (timeline.scrollX + direction * step).coerceIn(0, limit)
        timeline.scrollTo(position, 0)
        updateScrollStatus()
    }

    private fun refreshScore() {
        scoreView.refresh()
        syncSelection()
        updateScrollbar()
        moveToSelection()
    }

    // Follow the rendered audio clock, without starting a new scroll animation
    // on each UI tick. Clamp at both ends to avoid padding the score.
    private fun followPlayback() {
        if (!playbackRunning || timeline.width <= 0) return
        val x = scoreView.playheadX(playbackSlot)
        val limit = (scoreView.scoreRight() - timeline.width).coerceAtLeast(0)
        val target = (x - timeline.width / 2).coerceIn(0, limit)
        if (timeline.scrollX != target) timeline.scrollTo(target, 0)
        scoreView.invalidate()
    }

    private fun moveToSelection() {
        timeline.post {
            if (playbackRunning) return@post
            val left = scoreView.beatLeft(aligned(selected))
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
        stopPlayback()
        selected = aligned(step)
        val n = model.noteAt(selected)
        if (n.frequency != null) editOctave = n.label.last().digitToInt().coerceIn(1, 6)
        syncSelection()
    }

    private fun previewIfChanged(before: ScoreNote, after: ScoreNote) {
        if (before == after) return
        if (after.frequency == null) preview.silence()
        else preview.play(after.frequency)
    }

    /** Make the selected beat a rest, just like placing an individual pitch:
     * no undo-history entry. The rest key remains in the pitch-entry controls.
     * Beat insertion (which shifts notes) still uses editWithUndo separately.
     */
    private fun setSelectedRest() {
        stopPlayback()
        if ((selected until selected + gridSlots).all { model.noteAt(it).frequency == null }) return
        model.setRest(selected, gridSlots)
        preview.silence()
        syncSelection()
    }

    private fun choosePitch(pitch: String) {
        stopPlayback()
        val old = model.noteAt(selected)
        model.setPitch(selected, pitchNames.indexOf(pitch), editOctave, gridSlots)
        previewIfChanged(old, model.noteAt(selected))
        // Keep the chosen octave even when the next beat already has a note.
        // A manual selection (chooseBeat) may synchronize it to that note.
        if (autoAdvanceNotes) advanceToNextBeat(manual = false)
        else syncSelection()
    }

    /** Extend the score by one complete bar only when advancing past its end. */
    private fun advanceToNextBeat(manual: Boolean) {
        if (manual) stopPlayback()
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
        if (manual) chooseBeat(next)
        else {
            selected = next
            syncSelection()
        }
        moveToSelection()
    }

    private fun chooseOctave(value: Int) {
        // Register selector only. Never alter a note until a pitch key is pressed.
        stopPlayback()
        editOctave = value
        syncSelection()
    }

    private fun placePitch(beat: Int, semitone: Int, octave: Int) {
        stopPlayback()
        selected = aligned(beat)
        editOctave = octave.coerceIn(1, 6)
        val before = model.noteAt(selected)
        model.setPitch(selected, semitone, editOctave, gridSlots)
        previewIfChanged(before, model.noteAt(selected))
        syncSelection()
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
        timeline.layoutParams = (timeline.layoutParams as LinearLayout.LayoutParams).apply {
            height = if (landscape) 0 else ViewGroup.LayoutParams.WRAP_CONTENT
            weight = if (landscape) 1f else 0f
        }
        scoreView.setFitHeight(landscape)
        // Refresh after the resized window has been laid out, not against its old width.
        timeline.post {
            if (closed) return@post
            if (playbackRunning) followPlayback()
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
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(9), dp(6), dp(9), dp(13))
            setBackgroundColor(colors.surface)
        }
        val tempoRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val minusTempo = button("−1") { updateTempo(editorBpm - 1) }
        tempoRow.addView(minusTempo, LinearLayout.LayoutParams(dp(57), dp(38)))
        tempoLabel = label("", 15f, blue).apply {
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setOnClickListener { if (recorder == null && !countInActive) askExactTempo() }
        }
        tempoRow.addView(tempoLabel, LinearLayout.LayoutParams(0, dp(38), 1f))
        val plusTempo = button("+1") { updateTempo(editorBpm + 1) }
        tempoRow.addView(plusTempo, LinearLayout.LayoutParams(dp(57), dp(38)))
        append(root, tempoRow, 6)
        tempoBar = SeekBar(activity).apply {
            max = ScoreParser.MAX_BPM - ScoreParser.MIN_BPM
            progress = editorBpm - ScoreParser.MIN_BPM
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) updateTempo(progress + ScoreParser.MIN_BPM)
                }
                override fun onStartTrackingTouch(bar: SeekBar?) { }
                override fun onStopTrackingTouch(bar: SeekBar?) { }
            })
        }
        append(root, tempoBar)
        updateTempo(editorBpm)
        timeline = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = true
            isFillViewport = true
        }
        scoreView = StaffScoreView(activity, model,
            selectedBeat = { selected },
            playbackPosition = { if (playbackRunning) playbackSlot else null },
            gridSlots = { gridSlots },
            onBeat = { chooseBeat(it) },
            onStaffNote = { beat, natural, octave -> placePitch(beat, natural, octave) },
            onHorizontalPan = { pixels -> timeline.scrollBy(pixels, 0) })
        timeline.addView(scoreView, android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        append(pinnedScore, timeline, 0)
        val divisions = listOf("四分音符" to 4, "八分音符" to 2, "十六分音符" to 1)
        fun changeGrid(slots: Int) {
            if (countInActive || recorder != null || gridSlots == slots) return
            stopPlayback()
            gridSlots = slots
            selected = aligned(selected)
            gridButtons.forEachIndexed { i, b ->
                b.setTextColor(if (divisions[i].second == slots) blue else ink)
                b.setTypeface(null, if (divisions[i].second == slots) Typeface.BOLD else Typeface.NORMAL)
            }
            refreshScore()
        }
        divisions.forEach { (caption, slots) ->
            gridButtons.add(button(caption) { changeGrid(slots) }.apply {
                minWidth = 0; minimumWidth = 0; setPadding(0, 0, 0, 0)
                textSize = 12f
                setTextColor(if (slots == gridSlots) blue else ink)
                setTypeface(null, if (slots == gridSlots) Typeface.BOLD else Typeface.NORMAL)
            })
        }
        append(pinnedScore, row(*gridButtons.toTypedArray(), height = 36), 0)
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
                    if (fromUser) timeline.scrollTo(progress, 0)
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
            val available = (scoreView.scoreRight() - timeline.width).coerceAtLeast(0)
            val progress = timeline.scrollX.coerceIn(0, available)
            if (scoreScrollbar.progress != progress) scoreScrollbar.progress = progress
            updateScrollStatus()
        }
        timeline.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) {
                val limit = (scoreView.scoreRight() - timeline.width).coerceAtLeast(0)
                if (playbackRunning) followPlayback()
                else if (timeline.scrollX > limit) timeline.scrollTo(limit, 0)
                updateScrollbar()
            }
        }
        append(root, label("鼻歌・口笛から楽譜を作成（録音した範囲だけ上書き）", 13f, muted), 9)
        recordButton = button("● 先頭から録音") { toggleRecording(fromStart = true) }
        recordFromSelectionButton = button("● 選択位置から録音") {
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
        recordingStatus = label("音付き8カウント → マイク録音 → 選択した音符単位で音符化。", 12f, muted)
        append(root, recordingStatus, 3)
        playFromStartButton = button("▶最初から再生") { togglePlayback(fromStart = true) }
        playFromCurrentButton = button("▶選択位置から再生") { togglePlayback(fromStart = false) }
        for (b in arrayOf(playFromStartButton, playFromCurrentButton)) {
            b.setPadding(dp(2), 0, dp(2), 0)
            b.maxLines = 2
            b.setAutoSizeTextTypeUniformWithConfiguration(
                10, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP
            )
        }
        append(root, row(playFromStartButton, playFromCurrentButton, height = 48), 6)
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
        append(root, label("※ 4/4を維持：挿入時は末尾の休符を利用し、足りなければ1小節追加。削除後の末尾は休符になります。", 11f, muted), 3)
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
            button("全音符を1オクターブ下げる") {
                editWithUndo {
                    val moved = model.transposeAllOctaves(-1)
                    val note = model.noteAt(selected)
                    editOctave = note.label.lastOrNull()?.digitToIntOrNull()?.coerceIn(1, 6)
                        ?: (editOctave - 1).coerceIn(1, 6)
                    refreshScore()
                    Toast.makeText(activity, UiLanguage.text(activity, "${moved}音を1オクターブ下げました"), Toast.LENGTH_SHORT).show()
                }
            },
            button("全音符を1オクターブ上げる") {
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
        append(root, label("※ C1～B6の範囲を超える音符がある場合、全体の移動を取り消します。", 11f, muted), 3)

        append(root, row(
            button("◀ 前の位置") { chooseBeat((aligned(selected) - gridSlots).coerceAtLeast(0)); moveToSelection() },
            button("休符") { setSelectedRest() },
            button("次の位置 ▶") { advanceToNextBeat(manual = true) }, height = 40
        ), 4)

        // One header serves both the pitch-name and octave controls.
        octaveInfo = label("", 13f).apply { gravity = Gravity.CENTER }
        append(root, octaveInfo, 12)
        // These number buttons select the octave for the NEXT pitch input only.
        // Existing notes are never rewritten merely by changing this register.
        append(root, row(
            button("1") { chooseOctave(1) }, button("2") { chooseOctave(2) },
            button("3") { chooseOctave(3) }, button("4") { chooseOctave(4) },
            button("5") { chooseOctave(5) }, button("6") { chooseOctave(6) }, height = 38
        ), 2)
        autoAdvanceCheck = LocalizedCheckBox(activity).apply {
            text = "音符入力後に次の位置へ自動送り"
            textSize = 14f
            isChecked = autoAdvanceNotes
            setOnCheckedChangeListener { _, enabled ->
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
            button("${name.removeSuffix("#")}($japanese)${if (name.endsWith("#")) "#" else ""}") {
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
            addView(root)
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
            gravity = Gravity.CENTER_VERTICAL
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
        toolbar.addView(backButton, LinearLayout.LayoutParams(dp(52), dp(44)))
        applyButton = button("変更を反映") {
            try {
                val text = model.toScoreText()
                ScoreParser.parse(text) // Same validator as playback.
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
        // These are invisible hit zones; no height/padding/margin/drawable is changed.
        surface.registerSlider(scoreScrollbar, allowAbove = true)
        surface.registerSlider(tempoBar, allowAbove = false)

        dialog = Dialog(activity, if (UiTheme.isDark(activity))
            R.style.AppThemeDark else R.style.AppTheme)
        dialog.setContentView(surface)
        dialog.setOnDismissListener {
            closed = true
            stopRecording()
            stopPlayback()
            // "戻る" (or Android system Back) leaves the main screen untouched.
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
    private val trebleTop = d(77f)
    private val staffGap = d(8.5f)
    private val bottomTreble = trebleTop + 4 * staffGap
    // E4 on the treble bottom line -> D4 -> C4 -> B3 -> A3 on the bass top line.
    // Two staff gaps between these lines make the transition continuous, with
    // one half-line gap per diatonic step across the treble/bass boundary.
    private val bassTop = bottomTreble + 2 * staffGap
    private val bottomBass = bassTop + 4 * staffGap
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
    fun scoreRight(): Int = beatLeft(model.size) + d(17f).toInt()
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

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(colors.staffBackground)
        val saveCount = canvas.save()
        canvas.scale(1f, verticalScale)
        val cols = model.size
        val selected = selectedBeat()
        val playhead = playbackPosition()
        val cursorTop = numberBaseline + d(5f)
        val gridTop = numberBaseline + d(11f)
        // HorizontalScrollView exposes only a small clip of the potentially 16384-slot
        // score. Restrict all per-beat drawing to that clip so editor redraw remains
        // proportional to the viewport rather than the complete song length.
        val clip = canvas.clipBounds
        val firstVisible = ((clip.left - labelWidth) / beatWidth).toInt().coerceIn(0, cols)
        val lastVisible = (((clip.right - labelWidth) / beatWidth).toInt() + 2)
            .coerceIn(firstVisible, cols)
        for (beat in firstVisible until lastVisible) {
            val left = beatLeft(beat).toFloat()
            val cursor = (selected / gridSlots()) * gridSlots()
            if (playhead == null && beat in cursor until cursor + gridSlots()) rect(canvas, left, cursorTop,
                left + beatWidth, scoreHeight - d(10f), colors.selection)
            if (beat % 16 == 0) text(canvas, "${beat / 16 + 1}", left + d(9f), numberBaseline, 9f, gray)
            if (beat % gridSlots() == 0) {
                line(canvas, left, gridTop, left, scoreHeight - d(10f), colors.track, 0.5f)
            }
            if (beat > 0 && beat % 16 == 0) {
                val barX = left
                line(canvas, barX, trebleTop, barX, bottomTreble, gray, 1.35f)
                line(canvas, barX, bassTop, barX, bottomBass, gray, 1.35f)
            }
        }
        val staffLeft = max(d(6f), clip.left.toFloat())
        val staffRight = minOf(beatLeft(model.size).toFloat() + d(8f), clip.right.toFloat())
        if (staffLeft < staffRight) {
            for (row in 0..4) {
                line(canvas, staffLeft, trebleTop + row * staffGap, staffRight, trebleTop + row * staffGap, ink, 0.85f)
                line(canvas, staffLeft, bassTop + row * staffGap, staffRight, bassTop + row * staffGap, ink, 0.85f)
            }
        }
        // End-repeat barline (repeat from the beginning): two dots + thin/thick lines.
        // Space is reserved after the last note so the repeat sign isn't clipped.
        val endX = beatLeft(model.size).toFloat() + d(8f)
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
            drawNote(canvas, x, model.noteAt(beat), warning)
        }
        // Labels follow the editing grid; the note rectangles above still show every slot.
        // Include the leading column when the viewport begins partway through it.
        val slots = gridSlots()
        val firstLabel = (firstVisible / slots) * slots
        val selectedColumn = (selected / slots) * slots
        for (beat in firstLabel until minOf(lastVisible, model.size) step slots) {
            drawPitchLabel(canvas, beatLeft(beat).toFloat(), model.noteAt(beat),
                playhead == null && beat == selectedColumn, slots)
        }
        // Playback follows the audio clock's actual sixteenth slot, not the
        // editing grid's aligned selection. Draw over the notes for visibility.
        if (playhead != null && playhead >= 0.0 && playhead < model.size) {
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
        if (downBeat !in 0 until model.size || dragStartMidi < 0) return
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
        if (!isEnabled) return false
        val y = logicalY(event.y)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = y
                lastRawX = event.rawX
                downSlot = if (event.x >= labelWidth) ((event.x - labelWidth) / beatWidth).toInt() else -1
                downBeat = if (downSlot in 0 until model.size) beatAt(event.x) else -1
                gestureMode = 0
                dragStartMidi = if (downBeat in 0 until model.size) {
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
                    if (y > d(32f) && y < scoreHeight - d(18f)) {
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
