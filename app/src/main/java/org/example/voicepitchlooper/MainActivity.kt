package org.example.voicepitchlooper

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.content.Intent
import android.net.Uri
import java.io.ByteArrayOutputStream
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.ArrayAdapter
import android.widget.RadioGroup
import android.widget.RadioButton
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

class MainActivity : Activity() {
    private lateinit var scoreInput: EditText
    private lateinit var scoreEditorButton: Button
    private lateinit var scoreCopyButton: Button
    private lateinit var scoreRestoreButton: Button
    private lateinit var presetStore: ScorePresetStore
    private lateinit var presetButtons: Array<Button>
    private lateinit var savePresetButton: Button
    private lateinit var presetStatus: TextView
    private var currentPresetSlot: Int? = null
    private var loadedPresetScore: String? = null
    private var loadedPresetBpm: Double? = null
    private var currentBpm = ScoreParser.DEFAULT_BPM.toDouble()
    private lateinit var bpmStatus: TextView
    private var scoreEditor: PianoRollEditor? = null
    private var scoreLandscape = false
    private var resizeParts: (() -> Unit)? = null
    // Retained while this activity lives, even after the editor dialog closes.
    private var editorHistory: PianoRollEditor.HistoryCarry? = null
    private var pendingEditorMicPermission: (() -> Unit)? = null
    private var pendingStaffAudio: (() -> Unit)? = null
    private var pendingGameMediaPermission: (() -> Unit)? = null
    private lateinit var info: TextView
    private lateinit var inputDetectionInfo: TextView
    private var shownPerfRevision = -1
    private lateinit var startVoice: Button
    private lateinit var startRawAndroid: Button
    private lateinit var startRawPc: Button
    private lateinit var startTest: Button
    private lateinit var startPcVoice: Button
    private lateinit var startPcTest: Button
    private lateinit var startMidiAndroid: Button
    private lateinit var startMidiPc: Button
    private var midiSource: MidiScore? = null
    private var midiPlan: MidiPlaybackPlan? = null
    private var midiPlanRestMode: RestPlaybackMode? = null
    private var midiUri: Uri? = null
    private var midiChosenParts: Set<Int> = emptySet()
    private var midiLoop: MidiLoop? = null
    private var legacyMidiLoopBars: Pair<Int, Int>? = null
    private var midiBoostedParts: Set<Int> = emptySet()
    private var midiDrumDb = 0
    private var midiCeilingKey = 83
    private var midiPartBoostDb = MidiScore.DEFAULT_BOOST_DB
    private var midiFileName = ""
    private var pendingMidiTarget = OutputTarget.ANDROID
    private var midiPartPreviewPlayer: MidiPartPreviewPlayer? = null
    private var midiLibraryDialog: MidiLibraryDialog? = null
    private val midiSettingsStore by lazy { MidiSettingsStore(this, getSharedPreferences(AUDIO_PREFS, MODE_PRIVATE)) }
    private lateinit var pcUsbCheck: CheckBox
    private lateinit var pcHostInput: EditText
    private var pendingTarget = OutputTarget.ANDROID
    private var pendingDirectMic = false
    private var pendingMidiMode = false
    private var activeOutputTarget = OutputTarget.ANDROID
    // Which start button currently owns the running audio stream.
    // Only that button remains clickable, and it becomes the stop button.
    private var activeVoiceMode = false
    private var activeDirectMic = false
    private var activeMidiMode = false
    private var stoppingAudio = false
    private var speakerWarningShown = false
    private lateinit var voiceEngineSpinner: OutlinedSpinner
    private lateinit var languageSpinner: OutlinedSpinner
    private lateinit var pauseScoreOnSilenceCheck: CheckBox
    private lateinit var cpuAffinityCheck: CheckBox
    private lateinit var shortGapLegatoCheck: CheckBox
    private lateinit var noiseGateCheck: CheckBox
    private lateinit var noiseGateThresholdLabel: TextView
    private lateinit var noiseGateThresholdSlider: SeekBar
    private var noiseGateThresholdPercent: Int = 100
    private lateinit var scoreHighPassLabel: TextView
    private lateinit var scoreHighPassSlider: SeekBar
    private var scoreHighPassPercent: Int = 50
    private companion object {
        const val AUDIO_PREFS = "utamaru_audio_settings"
        const val SAVED_PC_HOST = "pc_host"
        const val SHORT_GAP_LEGATO_ENABLED = "short_gap_legato_enabled"
        const val GATE_THRESHOLD_PERCENT = "noise_gate_threshold_percent"
        const val SCORE_HIGH_PASS_PERCENT = "score_high_pass_percent"
        const val SAVED_PC_USB = "pc_use_usb"
        const val DEFAULT_PC_PREFIX = "192.168."
        const val USB_HOST = "127.0.0.1"
        const val REQUEST_MIDI_OPEN = 214
        const val REQUEST_MIDI_LIBRARY_PERMISSION = 215
        const val REQUEST_GAME_MEDIA_PERMISSION = 216
        const val REQUEST_STAFF_AUDIO = 218
        const val MIDI_LIBRARY_PERMISSION_ASKED = "midi_library_permission_asked"
        const val CPU_AFFINITY_MODE = "cpu_affinity_mode"
        const val MIDI_VELOCITY_VOLUME = "midi_velocity_volume"
        const val MIDI_PREVIEW_VELOCITY = "midi_preview_velocity"
        const val MIDI_CHORD_PRESENCE_DB = "midi_chord_presence_db"
        // New keys intentionally ignore stale settings from before the range UI was removed.
        const val PITCH_RANGE_MIN = "pitch_range_min_v2"
        const val PITCH_RANGE_MAX = "pitch_range_max_v2"
        const val AUTO_PITCH_RANGE = "auto_pitch_range"
        const val AUTO_PITCH_HZ = "auto_pitch_reference_hz"
        const val REQUEST_AUTO_PITCH_MIC = 217
    }
    private lateinit var pitchRangeSlider: PitchRangeSlider
    private lateinit var pitchRangeLabel: TextView
    private lateinit var pitchRangeDescription: TextView
    private var pitchRange = PitchRange.DEFAULT // manual range, never overwritten by auto
    private var autoPitchEnabled = false
    private var autoPitchHz: Double? = null
    private var lastAutoRange: PitchRange? = null
    private lateinit var autoPitchCheck: CheckBox
    private lateinit var autoPitchStatus: TextView
    private var autoPitchUpdating = false
    private var autoPitchDialog: AlertDialog? = null
    private var autoPitchCount: CountInClickPlayer? = null
    private var autoPitchCapture: AutoPitchCapture? = null
    private var autoPitchPermissionPending = false
    private lateinit var originalMonitorCheck: CheckBox
    private lateinit var outputBoostLabel: TextView
    private lateinit var outputBoostSlider: SeekBar
    private var outputBoostDb = 0
    private lateinit var restModeSpinner: OutlinedSpinner
    private var restMode = RestPlaybackMode.HOLD_LAST
    private lateinit var engine: AudioEngine
    private var active = false
    private var playingAndroidTest = false
    private var pendingMicStart = false
    private var lastAudioError: String? = null
    private val colors by lazy(LazyThreadSafetyMode.NONE) { UiTheme.palette(this) }
    private val ink get() = colors.ink
    private val muted get() = colors.muted
    private val blue get() = colors.accent

    private val backups by lazy {
        SettingsBackup(this, { active || stoppingAudio }) {
            mapOf("voice_engine" to VoiceEngine.entries[voiceEngineSpinner.selectedItemPosition].name,
                SAVED_PC_HOST to pcHostInput.text.toString(), SAVED_PC_USB to pcUsbCheck.isChecked,
                "gate_enabled" to noiseGateCheck.isChecked, "original_monitor" to originalMonitorCheck.isChecked)
        }
    }

    override fun attachBaseContext(newBase: Context) {
        SettingsBackup.recover(newBase)
        super.attachBaseContext(UiLanguage.wrap(newBase))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("ui_score_text", scoreInput.text.toString())
        outState.putString("ui_pc_host", pcHostInput.text.toString())
        outState.putDouble("ui_bpm_decimal", currentBpm)
        outState.putInt("ui_engine", voiceEngineSpinner.selectedItemPosition)
        outState.putBoolean("ui_pause_score_silence", pauseScoreOnSilenceCheck.isChecked)
        outState.putBoolean("ui_gate", noiseGateCheck.isChecked)
        outState.putInt("ui_gate_threshold_percent", noiseGateThresholdPercent)
        outState.putInt("ui_score_high_pass_percent", scoreHighPassPercent)
        outState.putBoolean("ui_original_monitor", originalMonitorCheck.isChecked)
        outState.putInt("ui_preset_slot", currentPresetSlot ?: -1)
        outState.putString("ui_loaded_score", loadedPresetScore)
        outState.putDouble("ui_loaded_bpm_decimal", loadedPresetBpm ?: -1.0)
        super.onSaveInstanceState(outState)
    }

    override fun onRetainNonConfigurationInstance(): Any? = editorHistory

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(if (UiTheme.isDark(this)) R.style.AppThemeDark else R.style.AppTheme)
        super.onCreate(savedInstanceState)
        scoreLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        @Suppress("DEPRECATION")
        editorHistory = lastNonConfigurationInstance as? PianoRollEditor.HistoryCarry
        engine = AudioEngine(
            context = applicationContext,
            onStatus = { status -> runOnUiThread {
                if (active && lastAudioError == null) renderStatus(status)
            } },
            onError = { error -> runOnUiThread {
                lastAudioError = error
                val receiverMissing = error == AudioEngine.RECEIVER_NOT_STARTED
                showMonitorError(if (receiverMissing) error else
                    "音声エラー: $error\n機種や音声経路によって48kHzが使えない場合があります。")
                Toast.makeText(this, UiLanguage.text(this,
                    if (receiverMissing) error else "音声エラーが発生しました"), Toast.LENGTH_LONG).show()
            } },
            onStopped = { runOnUiThread {
                stoppingAudio = false
                setRunning(false)
                lastAudioError?.let { error ->
                    showMonitorError(if (error == AudioEngine.RECEIVER_NOT_STARTED) error else
                        "音声エラー: $error\nエラー全文を共有してください。")
                }
            } }
        )
        presetStore = ScorePresetStore(this)
        restMode = try {
            RestPlaybackMode.valueOf(getSharedPreferences("utamaru_audio_settings", MODE_PRIVATE)
                .getString("rest_playback_mode", RestPlaybackMode.HOLD_LAST.name) ?: "")
        } catch (_: IllegalArgumentException) { RestPlaybackMode.HOLD_LAST }
        val audioSettings = getSharedPreferences("utamaru_audio_settings", MODE_PRIVATE)
        pitchRange = try {
            PitchRange(
                PitchRange.lowerStep(audioSettings.getFloat(PITCH_RANGE_MIN, 0.5f).toDouble()),
                PitchRange.upperStep(audioSettings.getFloat(PITCH_RANGE_MAX, 7.0f).toDouble()))
        } catch (_: IllegalArgumentException) { PitchRange.DEFAULT }
        autoPitchHz = audioSettings.getFloat(AUTO_PITCH_HZ, 0f).toDouble()
            .takeIf { it.isFinite() && it in 30.0..2100.0 }
        autoPitchEnabled = audioSettings.getBoolean(AUTO_PITCH_RANGE, false) && autoPitchHz != null
        noiseGateThresholdPercent = audioSettings.getInt(GATE_THRESHOLD_PERCENT, 100)
            .coerceIn(50, 300)
        scoreHighPassPercent = audioSettings.getInt(SCORE_HIGH_PASS_PERCENT, 50)
            .coerceIn(0, 90) / 5 * 5
        engine.setScoreHighPassPercent(scoreHighPassPercent)
        outputBoostDb = audioSettings.getInt("output_boost_db", 0)
            .coerceIn(0, OutputBoostProcessor.MAX_BOOST_DB)
        engine.setOutputBoostDb(outputBoostDb)
        buildUi()
        val savedEngine = audioSettings.getString("voice_engine", VoiceEngine.IMPROVED.name)
        // Migrate saved selections from the three-mode Signalsmith experiment.
        val selectedEngineName = when (savedEngine) {
            "SIGNALSMITH_FORMANT", "SIGNALSMITH_FORMANT_HARMONICS" -> VoiceEngine.SIGNALSMITH.name
            else -> savedEngine
        }
        val index = VoiceEngine.entries.indexOfFirst { it.name == selectedEngineName }
        voiceEngineSpinner.setSelection(index.takeIf { it >= 0 } ?: VoiceEngine.IMPROVED.ordinal)
        if (savedInstanceState == null) restoreLastPreset() else {
            scoreInput.setText(savedInstanceState.getString("ui_score_text", ScoreParser.DEFAULT_SCORE))
            savedInstanceState.getString("ui_pc_host")?.let { pcHostInput.setText(it) }
            updateBpm(savedInstanceState.getDouble("ui_bpm_decimal", savedInstanceState.getInt("ui_bpm", ScoreParser.DEFAULT_BPM).toDouble()))
            // Old ordinal 4/5 referred to extra Signalsmith variants.
            voiceEngineSpinner.setSelection(
                savedInstanceState.getInt("ui_engine", VoiceEngine.IMPROVED.ordinal)
                    .coerceIn(0, VoiceEngine.entries.lastIndex)
            )
            pauseScoreOnSilenceCheck.isChecked = savedInstanceState.getBoolean("ui_pause_score_silence", true)
            noiseGateCheck.isChecked = savedInstanceState.getBoolean("ui_gate", true)
            noiseGateThresholdPercent = savedInstanceState.getInt(
                "ui_gate_threshold_percent", noiseGateThresholdPercent).coerceIn(50, 300)
            noiseGateThresholdSlider.progress = (noiseGateThresholdPercent - 50) / 5
            updateNoiseGateThresholdLabel()
            scoreHighPassPercent = (savedInstanceState.getInt(
                "ui_score_high_pass_percent", scoreHighPassPercent).coerceIn(0, 90) / 5) * 5
            scoreHighPassSlider.progress = scoreHighPassPercent / 5
            engine.setScoreHighPassPercent(scoreHighPassPercent)
            updateScoreHighPassLabel()
            originalMonitorCheck.isChecked = savedInstanceState.getBoolean("ui_original_monitor", false)
            currentPresetSlot = savedInstanceState.getInt("ui_preset_slot", -1).takeIf { it >= 0 }
            loadedPresetScore = savedInstanceState.getString("ui_loaded_score")
            loadedPresetBpm = savedInstanceState.getDouble("ui_loaded_bpm_decimal", savedInstanceState.getInt("ui_loaded_bpm", -1).toDouble()).takeIf { it >= 0 }?.let(::normalizeScoreBpm)
            refreshPresetButtons()
        }
        restoreMidiSelection()
    }

    // Keep the footer in sync with the release version without changing it every update.
    private fun displayVersion(): String {
        @Suppress("DEPRECATION")
        val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        // Show the public version series (e.g. 0.8.7) without the internal build suffix.
        return version.substringBefore('-')
    }

    private fun dp(n: Int): Int = (resources.displayMetrics.density * n + 0.5f).toInt()
    private fun label(text: String, size: Float, bold: Boolean = false, color: Int = ink): TextView =
        LocalizedTextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    // Monitor messages use the normal theme foreground; errors alone are red.
    private fun showMonitor(message: String) {
        info.setTextColor(ink)
        info.text = message
    }

    private fun showMonitorError(message: String) {
        info.setTextColor(if (UiTheme.isDark(this)) Color.rgb(255, 105, 105)
            else Color.rgb(198, 40, 40))
        info.text = message
    }

    private fun add(parent: LinearLayout, view: View, topDp: Int = 0) {
        parent.addView(view, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(topDp) })
    }

    // Shared main-screen selector style, based on the original voice-engine selector.
    private fun addOutlinedSpinner(parent: LinearLayout, spinner: OutlinedSpinner) {
        val outline = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(7).toFloat()
            setColor(this@MainActivity.colors.selector)
            setStroke(dp(1), this@MainActivity.colors.border)
        }
        val selector = FrameLayout(this).apply { background = outline }
        spinner.apply {
            background = ColorDrawable(Color.TRANSPARENT)
            minimumHeight = dp(50)
            setPadding(dp(12), 0, dp(32), 0)
        }
        selector.addView(spinner, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(50)))
        val arrow = label("▾", 23f, color = blue).apply {
            gravity = Gravity.CENTER
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        selector.addView(arrow, FrameLayout.LayoutParams(dp(32), ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.END or Gravity.CENTER_VERTICAL))
        spinner.onExpandedChanged = { expanded ->
            arrow.rotation = if (expanded) 180f else 0f
            outline.setStroke(dp(1), if (expanded) blue else colors.border)
        }
        add(parent, selector, 5)
    }

    private fun buildUi() {
        window.statusBarColor = colors.background
        window.navigationBarColor = colors.background
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (UiTheme.isDark(this)) 0 else
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR

        val scroll = ScrollView(this).apply {
            setBackgroundColor(colors.background)
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(12), dp(22), dp(28))
            setOnApplyWindowInsetsListener { v, insets ->
                val sys = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(dp(22) + sys.left, dp(12) + sys.top,
                    dp(22) + sys.right, dp(28) + sys.bottom)
                insets
            }
        }
        scroll.addView(root)
        setContentView(scroll)

        add(root, label("楽譜を編集", 17f, true))
        add(root, label("例：D3A3F# GB3G3GF#4E4D4 A3B3C#4D4@80.1（1音=十六分音符、空白=十六分休符、#=半音上、数字=オクターブ、末尾の@以降=BPM）", 13f, color = muted), 5)
        scoreInput = EditText(this).apply {
            setSingleLine(true)
            // Single-line EditText can impose a 5000-character limit.
            filters = arrayOf(android.text.InputFilter.LengthFilter(ScoreParser.MAX_BEATS * 4 + 64))
            setText(ScoreParser.DEFAULT_SCORE)
            textSize = 21f
            setSelectAllOnFocus(true)
            setPadding(dp(12), dp(9), dp(12), dp(9))
        }
        add(root, scoreInput, 0)
        val shareRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
        }
        fun shareButton(title: Int, action: () -> Unit) = Button(this).apply {
            setText(title)
            isAllCaps = false
            setSingleLine(true)
            setHorizontallyScrolling(false)
            setPadding(dp(4), 0, dp(4), 0)
            setAutoSizeTextTypeUniformWithConfiguration(9, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            setOnClickListener { if (!active) action() }
            shareRow.addView(this, LinearLayout.LayoutParams(0, dp(48), 1f))
        }
        scoreCopyButton = shareButton(R.string.score_pack, ::copyPackedScore)
        scoreRestoreButton = shareButton(R.string.score_unpack, ::restorePackedScore)
        add(root, shareRow, 3)
        scoreEditorButton = LocalizedButton(this).apply {
            text = "♫ 五線譜で楽譜を編集"
            isAllCaps = false
            val dark = UiTheme.isDark(this@MainActivity)
            val states = arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf())
            backgroundTintList = ColorStateList(states, intArrayOf(
                Color.parseColor(if (dark) "#4E405F" else "#C5B7DA"),
                Color.parseColor(if (dark) "#8052C4" else "#7043B5")
            ))
            setTextColor(ColorStateList(states, intArrayOf(
                Color.parseColor(if (dark) "#C8BDD8" else "#46375D"), Color.WHITE
            )))
            setOnClickListener { openGraphicalEditor() }
        }
        add(root, scoreEditorButton, 7)
        bpmStatus = label("この楽譜：${formatScoreBpm(currentBpm)} BPM（末尾の@または五線譜編集で変更）", 12f, color = muted)
        add(root, bpmStatus, 3)
        scoreInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) { refreshScoreBpmStatus() }
        })
        add(root, label("楽譜プリセット", 16f, true), 16)
        presetStatus = label("保存した曲をタップして呼び出せます", 12f, color = muted)
        add(root, presetStatus, 3)
        val presetRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        presetButtons = Array(3) { index ->
            LocalizedButton(this).apply {
                isAllCaps = false
                textSize = 12f
                // Preserve the button background and size, but maximize name text width.
                setPadding(dp(2), 0, dp(2), 0)
                setSingleLine(false)
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setOnClickListener { recallPreset(index) }
                presetRow.addView(this, LinearLayout.LayoutParams(0, dp(53), 1f))
            }
        }
        val presetDark = UiTheme.isDark(this)
        val presetStates = arrayOf(
            intArrayOf(android.R.attr.state_selected, -android.R.attr.state_enabled),
            intArrayOf(android.R.attr.state_selected),
            intArrayOf(-android.R.attr.state_enabled),
            intArrayOf()
        )
        val presetBackground = ColorStateList(presetStates, intArrayOf(
            Color.parseColor("#B88954"), Color.parseColor("#FF9800"),
            Color.parseColor(if (presetDark) "#34363B" else "#EEEEEE"),
            Color.parseColor(if (presetDark) "#5A595B" else "#D6D7D7")
        ))
        val presetText = ColorStateList(presetStates, intArrayOf(
            Color.parseColor("#241506"), Color.parseColor("#241506"),
            Color.parseColor(if (presetDark) "#AEB0B4" else "#656565"),
            if (presetDark) Color.WHITE else Color.parseColor("#212121")
        ))
        presetButtons.forEach { button ->
            button.backgroundTintList = presetBackground
            button.setTextColor(presetText)
        }
        add(root, presetRow, 5)
        savePresetButton = LocalizedButton(this).apply {
            text = "現在の楽譜とBPMをプリセットに保存"
            isAllCaps = false
            setOnClickListener { selectSaveSlot() }
        }
        add(root, savePresetButton, 4)
        refreshPresetButtons()
        add(root, label("音声変換エンジン", 15f, true), 12)
        voiceEngineSpinner = OutlinedSpinner(this).apply {
            contentDescription = UiLanguage.text(this@MainActivity, "音声変換エンジンを選択")
            val entries = VoiceEngine.entries.map { engine ->
                if (engine.usesPitchEngine24() &&
                    !PitchEngine24Native.isAvailable)
                    UiLanguage.text(this@MainActivity, engine.caption + "（未導入・セットアップが必要）")
                else UiLanguage.text(this@MainActivity, engine.caption)
            }
            adapter = ArrayAdapter(this@MainActivity,
                android.R.layout.simple_spinner_item, entries).also {
                it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
        }
        addOutlinedSpinner(root, voiceEngineSpinner)
        add(root, label("切り替えは停止中のみ。MIDI音声変換では、選択に関わらず音質改善（PSOLA風）が使用されます。",
            12f, color = muted), 2)
        val settings = getSharedPreferences("utamaru_audio_settings", MODE_PRIVATE)
        pauseScoreOnSilenceCheck = LocalizedCheckBox(this).apply {
            text = "音声入力が無い間は楽譜を一時停止"
            textSize = 14f
            isChecked = settings.getBoolean("pause_score_on_silence", true)
            setOnCheckedChangeListener { _, checked ->
                settings.edit().putBoolean("pause_score_on_silence", checked).apply()
            }
        }
        add(root, pauseScoreOnSilenceCheck, 8)
        shortGapLegatoCheck = LocalizedCheckBox(this).apply {
            text = getString(R.string.short_gap_legato_title)
            textSize = 14f
            isChecked = settings.getBoolean(SHORT_GAP_LEGATO_ENABLED, false)
            setOnCheckedChangeListener { _, checked ->
                settings.edit().putBoolean(SHORT_GAP_LEGATO_ENABLED, checked).apply()
            }
        }
        add(root, shortGapLegatoCheck, 8)
        add(root, label(getString(R.string.short_gap_legato_desc), 12f, color = muted), 1)
        noiseGateCheck = LocalizedCheckBox(this).apply {
            text = "音声がないときのノイズ抑制（推奨）"
            textSize = 14f
            isChecked = settings.getBoolean("gate_enabled", true)
            setOnCheckedChangeListener { _, enabled -> settings.edit().putBoolean("gate_enabled", enabled).apply() }
        }
        add(root, noiseGateCheck, 8)
        noiseGateThresholdLabel = label("", 14f, true)
        updateNoiseGateThresholdLabel()
        add(root, noiseGateThresholdLabel, 6)
        noiseGateThresholdSlider = SeekBar(this).apply {
            // 50%..300%, increments of 5%. 100% exactly matches existing defaults.
            max = 50
            progress = (noiseGateThresholdPercent - 50) / 5
            contentDescription = getString(R.string.gate_threshold_title)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    noiseGateThresholdPercent = 50 + 5 * progress
                    updateNoiseGateThresholdLabel()
                    settings.edit().putInt(GATE_THRESHOLD_PERCENT, noiseGateThresholdPercent).apply()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) { }
                override fun onStopTrackingTouch(seekBar: SeekBar?) { }
            })
        }
        add(root, noiseGateThresholdSlider, 1)
        add(root, label(getString(R.string.gate_threshold_explanation), 12f, color = muted), 1)
        add(root, label(getString(R.string.score_hpf_title), 15f, true), 15)
        scoreHighPassLabel = label("", 14f, true)
        updateScoreHighPassLabel()
        add(root, scoreHighPassLabel, 4)
        scoreHighPassSlider = SeekBar(this).apply {
            max = 18  // 0..90% at 5% increments
            progress = scoreHighPassPercent / 5
            contentDescription = getString(R.string.score_hpf_content_desc)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    scoreHighPassPercent = progress * 5
                    engine.setScoreHighPassPercent(scoreHighPassPercent)
                    updateScoreHighPassLabel()
                    settings.edit().putInt(SCORE_HIGH_PASS_PERCENT, scoreHighPassPercent).apply()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) { }
                override fun onStopTrackingTouch(seekBar: SeekBar?) { }
            })
        }
        add(root, scoreHighPassSlider, 1)
        add(root, label(getString(R.string.score_hpf_desc), 12f, color = muted), 2)
        originalMonitorCheck = LocalizedCheckBox(this).apply {
            text = "原音モニター（変換を聴き比べる診断用）"
            textSize = 14f
            isChecked = settings.getBoolean("original_monitor", false)
            setOnCheckedChangeListener { _, enabled -> settings.edit().putBoolean("original_monitor", enabled).apply() }
        }
        voiceEngineSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?,
                                        position: Int, id: Long) {
                val supported = !VoiceEngine.entries[position].usesPitchEngine24()
                originalMonitorCheck.isEnabled = !active && supported
                if (!supported) originalMonitorCheck.isChecked = false
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) { }
        }

        cpuAffinityCheck = LocalizedCheckBox(this).apply {
            text = getString(R.string.cpu_affinity_big)
            textSize = 14f
            isChecked = settings.getString(CPU_AFFINITY_MODE, "BIG") != "AUTO"
            setOnCheckedChangeListener { _, checked ->
                settings.edit().putString(CPU_AFFINITY_MODE,
                    if (checked) "BIG" else "AUTO").apply()
            }
        }
        add(root, cpuAffinityCheck, 8)
        add(root, label(getString(R.string.cpu_affinity_desc), 12f, color = muted), 2)

        // Keep this section compact: title and current range have no extra font padding.
        add(root, label("ピッチ変換倍率の範囲", 15f, true).apply {
            includeFontPadding = false
        }, 8)
        autoPitchCheck = CheckBox(this).apply {
            text = getString(R.string.auto_pitch_range_title)
            textSize = 14f
            isChecked = autoPitchEnabled
            setOnCheckedChangeListener { _, checked ->
                if (!autoPitchUpdating) {
                    if (checked && !active) showAutoPitchEnableChoice()
                    else {
                        autoPitchEnabled = false
                        lastAutoRange = null
                        getSharedPreferences(AUDIO_PREFS, MODE_PRIVATE).edit()
                            .putBoolean(AUTO_PITCH_RANGE, false).apply()
                        refreshAutoPitchUi()
                    }
                }
            }
        }
        add(root, autoPitchCheck, 1)
        autoPitchStatus = label("", 12f, color = muted)
        add(root, autoPitchStatus, 1)
        pitchRangeLabel = label("", 14f, true).apply {
            includeFontPadding = false
        }
        updatePitchRangeLabel()
        add(root, pitchRangeLabel, 2)
        pitchRangeSlider = PitchRangeSlider(this).apply {
            setRange(pitchRange.minimum, pitchRange.maximum)
            onRangeChanged = { low, high ->
                pitchRange = PitchRange(low, high)
                updatePitchRangeLabel()
                getSharedPreferences("utamaru_audio_settings", MODE_PRIVATE).edit()
                    .putFloat(PITCH_RANGE_MIN, low.toFloat())
                    .putFloat(PITCH_RANGE_MAX, high.toFloat()).apply()
            }
        }
        add(root, pitchRangeSlider, 0)
        pitchRangeDescription = label(getString(R.string.pitch_range_slider_desc), 12f, color = muted)
        add(root, pitchRangeDescription, 2)
        refreshAutoPitchUi()

        add(root, label("休符の音声出力", 15f, true), 10)
        restModeSpinner = OutlinedSpinner(this).apply {
            contentDescription = UiLanguage.text(this@MainActivity, "休符の音声出力")
            val choices = RestPlaybackMode.entries
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item,
                choices.map { UiLanguage.text(this@MainActivity, it.caption) }).also {
                it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setSelection(restMode.ordinal)
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?,
                                            position: Int, id: Long) {
                    val choice = choices.getOrNull(position) ?: return
                    if (choice == restMode) return
                    if (active || stoppingAudio) {
                        this@MainActivity.restModeSpinner.setSelection(restMode.ordinal)
                        return
                    }
                    restMode = choice
                    settings.edit().putString("rest_playback_mode", restMode.name).apply()
                }
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) { }
            }
        }
        addOutlinedSpinner(root, restModeSpinner)
        add(root, label("直前の音程はループ末尾からも引き継ぎます。",
            12f, color = muted), 2)

        add(root, label("出力ブースト", 15f, true), 17)
        outputBoostLabel = label("", 15f, true)
        updateOutputBoostLabel()
        add(root, outputBoostLabel, 4)
        outputBoostSlider = SeekBar(this).apply {
            max = OutputBoostProcessor.MAX_BOOST_DB / OutputBoostProcessor.STEP_DB
            progress = outputBoostDb / OutputBoostProcessor.STEP_DB
            contentDescription = UiLanguage.text(this@MainActivity, "出力ブーストを調整")
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    outputBoostDb = progress * OutputBoostProcessor.STEP_DB
                    engine.setOutputBoostDb(outputBoostDb)
                    updateOutputBoostLabel()
                    getSharedPreferences("utamaru_audio_settings", MODE_PRIVATE).edit()
                        .putInt("output_boost_db", outputBoostDb).apply()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) { }
                override fun onStopTrackingTouch(seekBar: SeekBar?) { }
            })
        }
        add(root, outputBoostSlider, 2)
        add(root, label("再生中も変更可能。イヤホン出力を除き、上げすぎるとノイズ・ハウリングの危険があります。",
            12f, color = muted), 2)

        startTest = LocalizedButton(this).apply {
            text = "楽譜をテスト音で再生"
            isAllCaps = false
            visibility = View.GONE
            setOnClickListener {
                if (active) {
                    if (playingAndroidTest) stopAudio()
                } else begin(voiceMode = false, target = OutputTarget.ANDROID)
            }
        }
        add(root, label("スマホで使う（スピーカー・イヤホン出力）", 17f, true), 20)
        startVoice = LocalizedButton(this).apply {
            text = "マイク入力を音程変換して再生"
            isAllCaps = false
            setOnClickListener { toggleMicButton(OutputTarget.ANDROID, directMic = false) }
        }
        add(root, startVoice, 6)
        startMidiAndroid = LocalizedButton(this).apply {
            text = "マイク入力をMIDIを基に音程変換して再生"
            isAllCaps = false
            setOnClickListener { chooseMidiForPlayback(OutputTarget.ANDROID) }
        }
        add(root, startMidiAndroid, 5)
        startRawAndroid = LocalizedButton(this).apply {
            text = "マイク入力をそのまま再生"
            isAllCaps = false
            setOnClickListener { toggleMicButton(OutputTarget.ANDROID, directMic = true) }
        }
        add(root, startRawAndroid, 5)

        add(root, label("PC用マイク（USB / Wi-Fi）", 17f, true), 25)
        // Only migrate the legacy USB default. Keep explicitly entered addresses.
        val savedHost = settings.getString(SAVED_PC_HOST, null).orEmpty().trim()
        val manualHost = savedHost.takeUnless { it == USB_HOST && !settings.contains(SAVED_PC_USB) }.orEmpty()
        pcUsbCheck = CheckBox(this).apply {
            text = getString(R.string.pc_use_usb)
            textSize = 15f
            isChecked = settings.getBoolean(SAVED_PC_USB, manualHost.isEmpty())
        }
        add(root, pcUsbCheck, 6)
        add(root, label(getString(R.string.pc_wifi_address), 12f, color = muted), 4)
        pcHostInput = EditText(this).apply {
            setSingleLine(true)
            setText(manualHost.ifBlank { DEFAULT_PC_PREFIX })
            setSelection(length())
            textSize = 18f
            hint = getString(R.string.pc_wifi_hint)
            isEnabled = !pcUsbCheck.isChecked
        }
        add(root, pcHostInput, 4)
        pcUsbCheck.setOnCheckedChangeListener { _, usb ->
            pcHostInput.error = null
            pcHostInput.isEnabled = !active && !usb
            settings.edit().putBoolean(SAVED_PC_USB, usb).apply()
        }
        startPcTest = LocalizedButton(this).apply {
            text = "PCへテスト音を送る"
            isAllCaps = false
            visibility = View.GONE
            setOnClickListener { begin(voiceMode = false, target = OutputTarget.PC) }
        }
        startPcVoice = LocalizedButton(this).apply {
            text = "マイク入力を音程変換してPCへ送る"
            isAllCaps = false
            setOnClickListener { toggleMicButton(OutputTarget.PC, directMic = false) }
        }
        add(root, startPcVoice, 9)
        startMidiPc = LocalizedButton(this).apply {
            text = "マイク入力をMIDIを基に音程変換してPCへ送る"
            isAllCaps = false
            setOnClickListener { chooseMidiForPlayback(OutputTarget.PC) }
        }
        add(root, startMidiPc, 5)
        startRawPc = LocalizedButton(this).apply {
            text = "マイク入力をそのままPCへ送る"
            isAllCaps = false
            setOnClickListener { toggleMicButton(OutputTarget.PC, directMic = true) }
        }
        add(root, startRawPc, 5)
        add(root, label("デバッグモニター", 17f, true), 23)
        inputDetectionInfo = label("音声入力: —", 15f, true)
        add(root, inputDetectionInfo, 8)
        info = label("待機中。楽譜の試聴は五線譜編集画面から行えます。スマホ再生はAndroidのメディア出力先を設定。PC出力は受信プログラムを先に起動してください。", 15f)
            .apply { setLineSpacing(dp(5).toFloat(), 1.0f) }
        add(root, info, 9)
        add(root, label(
            "注意: 最初は音量を小さめに。" +
                "スピーカーの音をマイクが拾うとハウリングするため、距離を離してください。" +
                "アプリを離れると停止します。", 12f, color = muted
        ), 23)

        // The last control in the scrolling main screen, using the same outlined
        // selector style as the pitch conversion engine. All choices are persistent.
        add(root, label("表示言語", 15f, true), 22)
        languageSpinner = OutlinedSpinner(this).apply {
            contentDescription = UiLanguage.text(this@MainActivity, "表示言語")
            val names = listOf(UiLanguage.text(this@MainActivity, "自動（端末設定）"),
                "日本語", "繁體中文", "English")
            adapter = ArrayAdapter(this@MainActivity,
                android.R.layout.simple_spinner_item, names).also {
                    it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
                }
        }
        addOutlinedSpinner(root, languageSpinner)
        languageSpinner.setSelection(UiLanguage.choices.indexOf(UiLanguage.selected(this)).coerceAtLeast(0))
        languageSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?,
                                        position: Int, id: Long) {
                val newChoice = UiLanguage.choices.getOrNull(position) ?: return
                if (newChoice == UiLanguage.selected(this@MainActivity)) return
                if (active || stoppingAudio) {
                    Toast.makeText(this@MainActivity,
                        UiLanguage.text(this@MainActivity, "言語の切り替えは停止中のみ行えます"),
                        Toast.LENGTH_SHORT).show()
                    languageSpinner.setSelection(UiLanguage.choices.indexOf(UiLanguage.selected(this@MainActivity)))
                    return
                }
                UiLanguage.save(this@MainActivity, newChoice)
                recreate()
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) { }
        }
        // Three choices share one horizontal row; avoids a tall vertical theme menu.
        add(root, label(getString(R.string.theme_setting), 15f, true), 16)
        val themeGroup = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            contentDescription = getString(R.string.theme_setting)
        }
        val themeButtons = UiTheme.choices.mapIndexed { index, mode ->
            RadioButton(this).apply {
                id = View.generateViewId()
                text = getString(when (index) {
                    0 -> R.string.theme_auto_short
                    1 -> R.string.theme_light
                    else -> R.string.theme_dark
                })
                // The full name is available to screen readers even though the button is short.
                contentDescription = getString(when (index) {
                    0 -> R.string.theme_auto
                    1 -> R.string.theme_light
                    else -> R.string.theme_dark
                })
                buttonDrawable = null
                gravity = Gravity.CENTER
                textSize = 14f
                minHeight = dp(44)
                setPadding(dp(4), 0, dp(4), 0)
                isChecked = mode == UiTheme.selected(this@MainActivity)
                themeGroup.addView(this, RadioGroup.LayoutParams(0, dp(44), 1f).apply {
                    leftMargin = dp(2)
                    rightMargin = dp(2)
                })
            }
        }
        fun styleThemeChoices() {
            themeButtons.forEach { choice ->
                val chosen = choice.isChecked
                choice.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(7).toFloat()
                    setColor(if (chosen) this@MainActivity.colors.accent else this@MainActivity.colors.selector)
                    setStroke(dp(1), if (chosen) this@MainActivity.colors.accent else this@MainActivity.colors.border)
                }
                choice.setTextColor(if (chosen) {
                    if (UiTheme.isDark(this)) colors.background else Color.WHITE
                } else colors.ink)
            }
        }
        styleThemeChoices()
        add(root, themeGroup, 5)
        themeGroup.setOnCheckedChangeListener { _, checkedId ->
            val index = themeButtons.indexOfFirst { it.id == checkedId }
            val next = UiTheme.choices.getOrNull(index) ?: return@setOnCheckedChangeListener
            val current = UiTheme.selected(this@MainActivity)
            if (next == current) return@setOnCheckedChangeListener
            if (active || stoppingAudio) {
                Toast.makeText(this@MainActivity, getString(R.string.theme_switch_stopped),
                    Toast.LENGTH_SHORT).show()
                val oldIndex = UiTheme.choices.indexOf(current)
                if (oldIndex >= 0) themeGroup.check(themeButtons[oldIndex].id)
                styleThemeChoices()
                return@setOnCheckedChangeListener
            }
            UiTheme.save(this@MainActivity, next)
            recreate()
        }
        add(root, label(backups.title, 17f, true), 24)
        add(root, label(backups.note, 12f, color = muted), 5)
        val backupRow = LinearLayout(this)
        for (export in listOf(true, false)) {
            backupRow.addView(Button(this).apply {
                text = if (export) backups.save else backups.load
                isAllCaps = false
                setOnClickListener { backups.pick(export) }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        add(root, backupRow, 5)
        add(root, label("唄まる -UtaMaru- v${displayVersion()} Android12+ ©赫ねこ", 12f, color = muted).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            maxLines = 1
            // Fit one footer line even on narrower Android 12 devices.
            setAutoSizeTextTypeUniformWithConfiguration(9, 12, 1, TextView.AUTO_SIZE_TEXT_TYPE_UNIFORM)
        }, 18)
    }

    private fun updateScoreHighPassLabel() {
        if (::scoreHighPassLabel.isInitialized) {
            scoreHighPassLabel.text = if (scoreHighPassPercent == 0)
                getString(R.string.score_hpf_off)
            else getString(R.string.score_hpf_value, scoreHighPassPercent)
        }
    }

    private fun updateOutputBoostLabel() {
        if (::outputBoostLabel.isInitialized) {
            outputBoostLabel.text = String.format(Locale.JAPAN,
                "現在：+%d dB", outputBoostDb)
        }
    }

    private fun updatePitchRangeLabel() {
        if (::pitchRangeLabel.isInitialized) {
            val range = if (autoPitchEnabled) lastAutoRange else pitchRange
            val pending = range == null
            // Match the existing annotation style while retaining the numeric range style.
            pitchRangeLabel.textSize = if (pending) 12f else 14f
            pitchRangeLabel.setTextColor(if (pending) muted else ink)
            pitchRangeLabel.setTypeface(pitchRangeLabel.typeface, if (pending) Typeface.NORMAL else Typeface.BOLD)
            pitchRangeLabel.includeFontPadding = pending
            pitchRangeLabel.text = if (range == null) getString(R.string.auto_pitch_range_pending)
            else String.format(Locale.JAPAN, "現在の範囲：%.2f〜%.2f倍", range.minimum, range.maximum)
        }
    }

    private fun refreshAutoPitchUi() {
        if (!::autoPitchCheck.isInitialized || !::pitchRangeSlider.isInitialized ||
            !::pitchRangeDescription.isInitialized) return
        autoPitchUpdating = true
        autoPitchCheck.isChecked = autoPitchEnabled || autoPitchDialog != null
        autoPitchUpdating = false
        autoPitchCheck.isEnabled = !active && autoPitchDialog == null
        pitchRangeSlider.isEnabled = !active && !autoPitchEnabled && autoPitchDialog == null
        val manualVisibility = if (autoPitchEnabled) View.GONE else View.VISIBLE
        pitchRangeSlider.visibility = manualVisibility
        pitchRangeDescription.visibility = manualVisibility
        val displayed = if (autoPitchEnabled) lastAutoRange ?: pitchRange else pitchRange
        pitchRangeSlider.setRange(displayed.minimum, displayed.maximum)
        autoPitchStatus.visibility = if (autoPitchEnabled) View.VISIBLE else View.GONE
        autoPitchStatus.text = autoPitchHz?.let { getString(R.string.auto_pitch_registered, it) }.orEmpty()
        updatePitchRangeLabel()
    }

    private fun showAutoPitchEnableChoice() {
        if (active || autoPitchDialog != null) return
        val registeredHz = autoPitchHz
        if (registeredHz == null) {
            showAutoPitchRegistration()
            return
        }
        var registerAgain = false
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.auto_pitch_register_title)
            .setMessage(getString(R.string.auto_pitch_reuse_message, registeredHz))
            .setPositiveButton(R.string.auto_pitch_reuse) { _, _ ->
                autoPitchEnabled = true
                lastAutoRange = null
                getSharedPreferences(AUDIO_PREFS, MODE_PRIVATE).edit()
                    .putBoolean(AUTO_PITCH_RANGE, true).apply()
            }
            .setNeutralButton(R.string.auto_pitch_reregister) { _, _ ->
                registerAgain = true
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        autoPitchDialog = dialog
        dialog.setOnDismissListener {
            if (autoPitchDialog === dialog) {
                autoPitchDialog = null
                refreshAutoPitchUi()
                if (registerAgain && !active && !isFinishing && !isDestroyed) {
                    showAutoPitchRegistration()
                }
            }
        }
        dialog.show()
        refreshAutoPitchUi()
    }

    private fun showAutoPitchRegistration() {
        if (active || autoPitchDialog != null) return
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.auto_pitch_register_title)
            .setMessage(R.string.auto_pitch_register_message)
            .setPositiveButton(R.string.auto_pitch_record_start, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        autoPitchDialog = dialog
        dialog.setOnDismissListener {
            autoPitchCount?.cancel(); autoPitchCount = null
            autoPitchCapture?.cancel(); autoPitchCapture = null
            autoPitchPermissionPending = false
            if (autoPitchDialog === dialog) autoPitchDialog = null
            refreshAutoPitchUi()
        }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (autoPitchCount != null || autoPitchCapture != null || autoPitchPermissionPending) return@setOnClickListener
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                startAutoPitchCount(dialog)
            } else {
                autoPitchPermissionPending = true
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_AUTO_PITCH_MIC)
            }
        }
        refreshAutoPitchUi()
    }

    private fun startAutoPitchCount(dialog: AlertDialog) {
        if (autoPitchDialog !== dialog || active) return
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
        dialog.setMessage(getString(R.string.auto_pitch_count, 4))
        autoPitchCount = CountInClickPlayer(this, 100.0,
            onCount = { count ->
                if (autoPitchDialog === dialog) dialog.setMessage(getString(R.string.auto_pitch_count, count))
            }, onFinished = { failure ->
                if (autoPitchDialog === dialog) {
                    autoPitchCount = null
                    if (failure != null) autoPitchFailed(dialog)
                    else {
                        dialog.setMessage(getString(R.string.auto_pitch_recording))
                        autoPitchCapture = AutoPitchCapture { hz -> runOnUiThread {
                            if (autoPitchDialog === dialog) {
                                autoPitchCapture = null
                                if (hz == null) autoPitchFailed(dialog)
                                else {
                                    autoPitchHz = hz
                                    autoPitchEnabled = true
                                    lastAutoRange = null
                                    getSharedPreferences(AUDIO_PREFS, MODE_PRIVATE).edit()
                                        .putFloat(AUTO_PITCH_HZ, hz.toFloat())
                                        .putBoolean(AUTO_PITCH_RANGE, true).apply()
                                    dialog.dismiss()
                                    Toast.makeText(this, getString(R.string.auto_pitch_registered, hz), Toast.LENGTH_SHORT).show()
                                }
                            }
                        } }.also { it.start() }
                    }
                }
            }, beats = 4).also { it.start() }
    }

    private fun autoPitchFailed(dialog: AlertDialog) {
        dialog.setMessage(getString(R.string.auto_pitch_record_failed))
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
    }

    private fun updateBpm(value: Double) {
        currentBpm = normalizeScoreBpm(value)
        refreshScoreBpmStatus()
    }

    private fun copyPackedScore() {
        val text = scoreInput.text.toString()
        val code = try {
            ScoreClipboard.pack(text, currentBpm).also {
                val expected = if ('@' in text) text else text + "@" + formatScoreBpm(currentBpm)
                check(ScoreClipboard.unpack(it) == expected)
            }
        } catch (e: Exception) {
            scoreInput.error = getString(R.string.score_pack_invalid)
            return
        }
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("UtaMaru", code))
            Toast.makeText(this, getString(R.string.score_pack_done, text.length, code.length, ScoreClipboard.leadingRests(text)), Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, R.string.score_pack_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun restorePackedScore() {
        val restored = try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            val clip = requireNotNull(clipboard.primaryClip)
            require(clip.itemCount == 1)
            ScoreClipboard.unpack(requireNotNull(clip.getItemAt(0).text).toString())
        } catch (e: Exception) {
            Toast.makeText(this, R.string.score_unpack_invalid, Toast.LENGTH_LONG).show()
            return
        }
        fun applyScore() {
            if (active) return
            scoreInput.setText(restored)
            // Show the beginning, including silent slots, after import.
            scoreInput.setSelection(0)
            scoreInput.scrollTo(0, 0)
            scoreInput.error = null
            splitScoreTextTempo(restored).bpm?.let(::updateBpm)
            currentPresetSlot = null
            loadedPresetScore = null
            loadedPresetBpm = null
            refreshPresetButtons()
            Toast.makeText(this, getString(R.string.score_unpack_done, ScoreClipboard.leadingRests(restored)), Toast.LENGTH_LONG).show()
        }
        if (scoreInput.length() > 0 && hasUnsavedEdits() && scoreInput.text.toString() != restored) {
            AlertDialog.Builder(this)
                .setTitle(UiLanguage.text(this, "編集中の変更を破棄しますか？"))
                .setMessage(R.string.score_unpack_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.score_unpack) { _, _ -> applyScore() }
                .show()
        } else applyScore()
    }

    private fun refreshScoreBpmStatus() {
        // Show a valid suffix immediately, without rewriting partially typed text.
        val displayBpm = runCatching { splitScoreTextTempo(scoreInput.text.toString()).bpm }
            .getOrNull() ?: currentBpm
        bpmStatus.text = "この楽譜：${formatScoreBpm(displayBpm)} BPM（末尾の@または五線譜編集で変更）"
    }

    /** All consumers of the main score field use the same validation and tempo. */
    private fun parseMainScore(): List<ScoreNote> {
        val input = splitScoreTextTempo(scoreInput.text.toString())
        val notes = ScoreParser.parseCompleteMeasures(input.scoreText)
        input.bpm?.let(::updateBpm)
        return notes
    }

    /** Permission is requested only when the user starts recording in the editor. */
    fun ensureEditorMicrophonePermission(onGranted: () -> Unit) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            onGranted()
        } else {
            pendingEditorMicPermission = onGranted
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 102)
        }
    }

    private fun refreshPresetButtons() {
        for (i in 0..2) {
            val stored = presetStore.load(i)
            val caption = stored?.name ?: "未保存"
            presetButtons[i].text = "${i + 1}\n$caption"
            presetButtons[i].isSelected = i == currentPresetSlot
        }
        val slot = currentPresetSlot
        presetStatus.visibility = if (slot == null) View.VISIBLE else View.GONE
        if (slot == null) presetStatus.text = "未選択の楽譜（保存先は下のボタンで指定）"
    }

    private fun restoreLastPreset() {
        val slot = presetStore.lastSlot() ?: return
        val item = presetStore.load(slot) ?: return
        applyPreset(slot, item)
    }

    private fun applyPreset(slot: Int, item: SavedScorePreset) {
        showScoreWithTempo(item.scoreText, item.bpm)
        currentPresetSlot = slot
        loadedPresetScore = item.scoreText
        loadedPresetBpm = item.bpm
        presetStore.markLastSlot(slot)
        refreshPresetButtons()
        Toast.makeText(this, UiLanguage.text(this, "${item.name}を読み込みました"), Toast.LENGTH_SHORT).show()
    }

    private fun hasUnsavedEdits(): Boolean {
        val current = runCatching { splitScoreTextTempo(scoreInput.text.toString()) }
            .getOrNull() ?: return true
        val loaded = loadedPresetScore ?: ScoreParser.DEFAULT_SCORE
        val savedBpm = loadedPresetBpm ?: ScoreParser.DEFAULT_BPM.toDouble()
        // A suffix alone is not a score edit; compare its effective tempo separately.
        return current.scoreText != loaded || (current.bpm ?: currentBpm) != savedBpm
    }

    private fun recallPreset(slot: Int) {
        if (active) return
        val item = presetStore.load(slot)
        if (item == null) {
            Toast.makeText(this, UiLanguage.text(this, "${slot + 1}番は未保存です。下の保存ボタンから登録できます"), Toast.LENGTH_LONG).show()
            return
        }
        if (hasUnsavedEdits()) {
            AlertDialog.Builder(this)
                .setTitle(UiLanguage.text(this, "編集中の変更を破棄しますか？"))
                .setMessage(UiLanguage.text(this, "現在の楽譜やBPMには未保存の変更があります。${item.name}を読み込むと元に戻せません。"))
                .setNegativeButton(UiLanguage.text(this, "キャンセル"), null)
                .setPositiveButton(UiLanguage.text(this, "読み込む")) { _, _ -> applyPreset(slot, item) }
                .show()
        } else applyPreset(slot, item)
    }

    private fun selectSaveSlot() {
        if (active) return
        val score = try {
            ScoreParser.serialize(parseMainScore())
        } catch (e: Exception) {
            scoreInput.error = UiLanguage.text(this, e.message.orEmpty())
            Toast.makeText(this, UiLanguage.text(this, "楽譜の入力を確認してください"), Toast.LENGTH_SHORT).show()
            return
        }
        val bpm = currentBpm
        val captions = Array(3) { index ->
            val existing = presetStore.load(index)
            "${index + 1}番：${existing?.name ?: "（未保存）"}"
        }
        AlertDialog.Builder(this)
            .setTitle(UiLanguage.text(this, "保存先のプリセットを選択"))
            .setItems(captions) { _, selected -> askPresetName(selected, score, bpm) }
            .setNegativeButton(UiLanguage.text(this, "キャンセル"), null)
            .show()
    }

    private fun askPresetName(slot: Int, score: String, bpm: Double) {
        val old = presetStore.load(slot)
        val nameInput = EditText(this).apply {
            setSingleLine(true)
            setText(old?.name ?: "曲${slot + 1}")
            setSelectAllOnFocus(true)
            hint = UiLanguage.text(this@MainActivity, "曲名")
        }
        AlertDialog.Builder(this)
            .setTitle(UiLanguage.text(this, "${slot + 1}番に${if (old == null) "保存" else "上書き保存"}"))
            .setMessage(UiLanguage.text(this, "曲名を入力してください。楽譜とBPMを一緒に保存します。"))
            .setView(nameInput)
            .setNegativeButton(UiLanguage.text(this, "キャンセル"), null)
            .setPositiveButton(UiLanguage.text(this, "保存")) { _, _ ->
                val name = nameInput.text.toString().trim().take(24).ifBlank { "曲${slot + 1}" }
                val stored = SavedScorePreset(name, score, bpm)
                if (presetStore.save(slot, stored)) {
                    // The saved text uses complete measures, including trailing rests.
                    showScoreWithTempo(score, bpm)
                    currentPresetSlot = slot
                    loadedPresetScore = score
                    loadedPresetBpm = bpm
                    refreshPresetButtons()
                    Toast.makeText(this, UiLanguage.text(this, "${name}を${slot + 1}番に保存しました"), Toast.LENGTH_LONG).show()
                } else Toast.makeText(this, UiLanguage.text(this, "保存できませんでした"), Toast.LENGTH_LONG).show()
            }.show()
    }

    private fun showScoreWithTempo(notes: String, bpm: Double) {
        // Preserve every rest before the suffix, including trailing spaces.
        val text = notes + "@" + formatScoreBpm(bpm)
        scoreInput.setText(text)
        scoreInput.setSelection(text.length)
        updateBpm(bpm)
    }

    private fun openGraphicalEditor() {
        if (active) return
        val parsed = try { parseMainScore() }
                     catch (e: Exception) {
                         scoreInput.error = UiLanguage.text(this, e.message.orEmpty())
                         Toast.makeText(this, UiLanguage.text(this, "楽譜の文字入力を確認してください"), Toast.LENGTH_SHORT).show()
                         return
                     }
        scoreEditor = PianoRollEditor(
            activity = this,
            source = parsed,
            initialBpm = currentBpm,
            onSave = { scoreText, updatedBpm ->
                showScoreWithTempo(scoreText, updatedBpm)
            },
            carriedHistory = editorHistory,
            onHistorySaved = { state -> editorHistory = state }
        ).also { it.show(scoreLandscape) }
    }

    private fun chooseMidiForPlayback(target: OutputTarget) {
        if (active) {
            if (activeVoiceMode && activeMidiMode && activeOutputTarget == target) stopAudio()
            return
        }
        if (stoppingAudio) return
        pendingMidiTarget = target
        if (midiSource == null && midiUri != null) {
            try {
                // Keep a saved MIDI editable even if its playback preparation fails.
                midiSource = readMidi(midiUri!!).restoreOctaves(midiSettingsStore.find(midiUri)?.settings)
                midiPlan = null
                midiPlanRestMode = null
            } catch (_: Exception) {
                midiSource = null
                midiPlan = null
                midiPlanRestMode = null
            }
        }
        if (midiSource == null) {
            openMidiFile()
            return
        }
        showSavedMidiSettings(target)
    }

    /** Keep MIDI settings notes and buttons in a single compact content layout.
     *  Native AlertDialog buttons reserve extra vertical space on some devices. */
    private fun addMidiSettingsActions(panel: LinearLayout,
                                       actions: List<Pair<String, () -> Unit>>) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(4))
        }
        val ripple = android.util.TypedValue()
        val hasRipple = theme.resolveAttribute(
            android.R.attr.selectableItemBackground, ripple, true)
        for ((title, action) in actions) {
            val button = TextView(this).apply {
                text = UiLanguage.text(this@MainActivity, title)
                textSize = 13f
                setTextColor(blue)
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                minimumHeight = dp(44)
                setPadding(dp(2), dp(3), dp(2), dp(3))
                if (hasRipple && ripple.resourceId != 0) {
                    setBackgroundResource(ripple.resourceId)
                }
                setOnClickListener { action() }
            }
            row.addView(button, LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        panel.addView(row, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private inner class MidiLoopControls(
        private val source: MidiScore, private val parts: Set<Int>,
        initial: MidiLoop?
    ) {
        private val total = source.durationSamples
        private val noteRange = source.selectedNoteRange(parts)
        private var range = MidiTimeRange.initial(initial, total)
        private val enabled = CheckBox(this@MainActivity).apply {
            setText(R.string.midi_loop_enable); isChecked = initial != null
        }
        private val a = label(MidiTimeRange.format(range.a), 14f, bold = true).apply {
            gravity = Gravity.CENTER; maxLines = 1
            includeFontPadding = false
            setAutoSizeTextTypeUniformWithConfiguration(9, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }
        private val b = label(MidiTimeRange.format(range.b), 14f, bold = true).apply {
            gravity = Gravity.CENTER; maxLines = 1
            includeFontPadding = false
            setAutoSizeTextTypeUniformWithConfiguration(9, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }
        private val rangeSlider = MidiTimeRangeSlider(this@MainActivity, total).apply {
            setRange(range.a, range.b)
            onRangeChanged = { first, last -> changeRange(MidiLoop(first, last)) }
            onPlaybackSeek = { position -> seekPreview(position) }
        }
        private val buttons = mutableListOf<Button>()
        private var playing: Button? = null
        private var playingMode: MidiPreview? = null
        private var playingWrapRemaining = false
        private var shownTimeStep = -1L
        private val playbackTime = label(getString(R.string.midi_loop_current_time, "—"), 14f, bold = true).apply {
            gravity = Gravity.CENTER
            maxLines = 1
        }
        private fun stepButton(name: String, delta: Int, action: () -> Unit) = TextView(this@MainActivity).apply {
            text = if (delta < 0) "−" else "+"
            textSize = 22f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextColor(blue)
            contentDescription = getString(if (delta < 0) R.string.midi_loop_previous_bar
                else R.string.midi_loop_next_bar, name)
            isClickable = true; isFocusable = true
            val ripple = android.util.TypedValue()
            if (theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true) &&
                ripple.resourceId != 0) setBackgroundResource(ripple.resourceId)
            installMidiStepRepeat(this, action)
        }
        private val aMinus = stepButton("A", -1) { changeRange(MidiTimeRange.step(range, total, true, -1)) }
        private val aPlus = stepButton("A", 1) { changeRange(MidiTimeRange.step(range, total, true, 1)) }
        private val bMinus = stepButton("B", -1) { changeRange(MidiTimeRange.step(range, total, false, -1)) }
        private val bPlus = stepButton("B", 1) { changeRange(MidiTimeRange.step(range, total, false, 1)) }
        private val autoA = Button(this@MainActivity).apply {
            setText(R.string.midi_loop_auto_start); textSize = 12f; isAllCaps = false
            setOnClickListener { noteRange?.let { changeRange(MidiTimeRange.autoStart(range, it)) } }
        }
        private val autoB = Button(this@MainActivity).apply {
            setText(R.string.midi_loop_auto_end); textSize = 12f; isAllCaps = false
            setOnClickListener { noteRange?.let { changeRange(MidiTimeRange.autoEnd(range, it)) } }
        }
        private fun timeStepper(name: String, value: TextView, minus: TextView, plus: TextView) =
            LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(label(name, 14f, bold = true).apply {
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                })
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    // Fit the glyphs even with increased system font scaling.
                    val rowHeight = maxOf(dp(26), minus.lineHeight, plus.lineHeight)
                    addView(minus, LinearLayout.LayoutParams(dp(36), rowHeight))
                    addView(value, LinearLayout.LayoutParams(0, rowHeight, 1f))
                    addView(plus, LinearLayout.LayoutParams(dp(36), rowHeight))
                }, LinearLayout.LayoutParams(-1, -2))
            }
        private val timeRow = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(timeStepper("A", a, aMinus, aPlus), LinearLayout.LayoutParams(0, -2, 1f))
            addView(timeStepper("B", b, bMinus, bPlus), LinearLayout.LayoutParams(0, -2, 1f))
        }
        private fun changeRange(next: MidiLoop) {
            if (!enabled.isChecked || next.a < 0 || next.b <= next.a || next.b > total || next == range) return
            if (playing != null) stop()
            range = next
            a.text = MidiTimeRange.format(range.a); b.text = MidiTimeRange.format(range.b)
            rangeSlider.setRange(range.a, range.b)
            updateEnabled()
        }
        val view = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(enabled)
            addView(label(getString(R.string.midi_loop_hint, MidiTimeRange.format(total)), 13f))
            addView(timeRow)
            addView(rangeSlider, LinearLayout.LayoutParams(-1, -2))
            addView(label(getString(R.string.midi_loop_preview_hint), 12f))
            addView(playbackTime)
            val row = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
            fun addCompactButton(button: Button, weight: Float) {
                button.minimumWidth = 0
                button.minWidth = 0
                button.setPadding(dp(2), dp(2), dp(2), dp(2))
                button.maxLines = 1
                button.setAutoSizeTextTypeUniformWithConfiguration(9, 12, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                row.addView(button, LinearLayout.LayoutParams(0, dp(48), weight))
            }
            addCompactButton(autoA, 1.3f)
            for ((mode, title) in listOf(MidiPreview.A to R.string.midi_loop_preview_a,
                MidiPreview.B to R.string.midi_loop_preview_b)) {
                val button = Button(this@MainActivity).apply {
                    setText(title); textSize = 12f; isAllCaps = false
                    setOnClickListener { play(this, mode) }
                }
                buttons.add(button)
                addCompactButton(button, 1f)
            }
            addCompactButton(autoB, 1.3f)
            addView(row)
            enabled.setOnCheckedChangeListener { _, _ -> stop(); updateEnabled() }
            updateEnabled()
        }
        private fun updateEnabled() {
            val on = enabled.isChecked
            fun stepEnabled(button: TextView, allowed: Boolean) {
                button.isEnabled = on && allowed
                button.alpha = if (button.isEnabled) 1f else 0.35f
            }
            stepEnabled(aMinus, MidiTimeRange.step(range, total, true, -1) != range)
            stepEnabled(aPlus, MidiTimeRange.step(range, total, true, 1) != range)
            stepEnabled(bMinus, MidiTimeRange.step(range, total, false, -1) != range)
            stepEnabled(bPlus, MidiTimeRange.step(range, total, false, 1) != range)
            autoA.isEnabled = on && noteRange != null
            autoB.isEnabled = on && noteRange != null
            a.alpha = if (on) 1f else 0.45f
            b.alpha = a.alpha
            rangeSlider.isEnabled = on && total > MidiTimeRange.minGap(total)
            rangeSlider.alpha = if (rangeSlider.isEnabled) 1f else 0.45f
            buttons.forEach { it.isEnabled = on }
        }
        fun selection(): MidiLoop? = if (enabled.isChecked) range else null
        private fun resetButtons() {
            for ((i, id) in listOf(R.string.midi_loop_preview_a, R.string.midi_loop_preview_b).withIndex())
                buttons.getOrNull(i)?.setText(id)
            playing = null
            playingMode = null
            playingWrapRemaining = false
            rangeSlider.previewPlaying = false
            rangeSlider.setPlaybackPosition(null)
            shownTimeStep = -1L
            playbackTime.text = getString(R.string.midi_loop_current_time, "—")
        }
        fun stop() { stopMidiPartPreview(); resetButtons() }
        fun onVelocityChanged() {
            val button = playing ?: return
            val mode = playingMode ?: return
            if (!enabled.isChecked || midiPartPreviewPlayer == null) return
            // Rebuild the same preview with the newly saved velocity setting.
            startPreview(button, mode)
        }
        private fun play(button: Button, mode: MidiPreview) {
            if (playing === button && midiPartPreviewPlayer != null) { stop(); return }
            startPreview(button, mode)
        }
        private fun seekPreview(position: Long) {
            val button = playing ?: return
            val mode = playingMode ?: return
            if (!enabled.isChecked || midiPartPreviewPlayer == null) return
            startPreview(button, mode, position, playingWrapRemaining)
        }
        private fun startPreview(button: Button, mode: MidiPreview,
                                 seekPosition: Long? = null, wrapAfterSeek: Boolean = true) {
            stop()
            try {
                val loop = selection()
                val player = MidiPartPreviewPlayer(applicationContext)
                midiPartPreviewPlayer = player; playing = button; button.setText(R.string.midi_loop_stop)
                playingMode = mode
                val timeline = source.previewTimeline(loop, mode, seekPosition, wrapAfterSeek)
                playingWrapRemaining = timeline.ranges.size > 1
                rangeSlider.previewPlaying = true
                val start = timeline.ranges.first().first
                rangeSlider.setPlaybackPosition(start)
                playbackTime.text = getString(R.string.midi_loop_current_time, MidiTimeRange.format(start))
                val useVelocity = getSharedPreferences(AUDIO_PREFS, MODE_PRIVATE)
                    .getBoolean(MIDI_VELOCITY_VOLUME, false)
                player.playSelected(source, parts, 0, loop, mode, useVelocity = useVelocity,
                    seekPosition = seekPosition, wrapAfterSeek = wrapAfterSeek, onPosition = { position, wrapRemaining ->
                    if (midiPartPreviewPlayer === player) {
                        playingWrapRemaining = wrapRemaining
                        rangeSlider.setPlaybackPosition(position)
                        // Tenths of a second for a stable, readable live time display.
                        val step = position / MidiTimeRange.STEP
                        if (shownTimeStep != step) {
                            shownTimeStep = step
                            val time = MidiTimeRange.format(step * MidiTimeRange.STEP)
                            playbackTime.text = getString(R.string.midi_loop_current_time, time)
                        }
                    }
                }) { error ->
                    if (midiPartPreviewPlayer === player) {
                        midiPartPreviewPlayer = null; resetButtons()
                        if (error != null) Toast.makeText(this@MainActivity,
                            UiLanguage.text(this@MainActivity, error.message ?: getString(R.string.midi_library_open_error)), Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                stop()
                Toast.makeText(this@MainActivity, UiLanguage.text(this@MainActivity, e.message ?: getString(R.string.midi_library_open_error)), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun addMidiVelocityVolumeSetting(content: LinearLayout, onChanged: () -> Unit) {
        val settings = getSharedPreferences(AUDIO_PREFS, MODE_PRIVATE)
        val check = CheckBox(this).apply {
            setText(R.string.midi_velocity_volume)
            textSize = 14f
            isChecked = settings.getBoolean(MIDI_VELOCITY_VOLUME, false)
            setOnCheckedChangeListener { _, checked ->
                settings.edit().putBoolean(MIDI_VELOCITY_VOLUME, checked).apply()
                onChanged()
            }
        }
        add(content, check, 8)
    }

    private fun midiChordPresenceDb(): Int = getSharedPreferences(AUDIO_PREFS, MODE_PRIVATE)
        .getInt(MIDI_CHORD_PRESENCE_DB, ChordPresence.DEFAULT_DB).coerceIn(0, ChordPresence.MAX_DB)

    private fun addMidiChordPresenceSetting(content: LinearLayout) {
        val settings = getSharedPreferences(AUDIO_PREFS, MODE_PRIVATE)
        val initialDb = midiChordPresenceDb()
        val amountLabel = label(getString(R.string.midi_chord_presence_amount, initialDb), 14f, true)
        add(content, amountLabel, 8)
        add(content, SeekBar(this).apply {
            max = ChordPresence.MAX_DB
            progress = initialDb
            contentDescription = amountLabel.text
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    amountLabel.text = getString(R.string.midi_chord_presence_amount, progress)
                    seekBar?.contentDescription = amountLabel.text
                    settings.edit().putInt(MIDI_CHORD_PRESENCE_DB, progress).apply()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }, 1)
        add(content, label(getString(R.string.midi_chord_presence_hint), 12f, color = muted), 2)
    }

    private fun midiSettingsPanel(content: LinearLayout): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(ScrollView(this@MainActivity).apply {
            isFillViewport = false; addView(content)
        }, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun showSavedMidiSettings(target: OutputTarget) {
        val source = midiSource ?: return
        if (source.parts.none { it.id in midiChosenParts && it.channel != 9 }) {
            // A saved draft may contain only drums, or no parts at all.
            // Keep it editable without allowing it to enter playback settings.
            chooseMidiParts(target, source, midiUri, midiFileName)
            return
        }
        showMidiSettings(target, source, midiUri, midiFileName, midiChosenParts,
            midiBoostedParts, midiPartBoostDb, savedMidiLoop(source))
    }

    private fun midiLibraryPermission(): String =
        if (android.os.Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    private fun hasMidiLibraryPermission(): Boolean =
        checkSelfPermission(midiLibraryPermission()) == PackageManager.PERMISSION_GRANTED

    internal fun ensureStaffAudioPermission(onGranted: () -> Unit) {
        if (StaffGameBgmLibrary.canReadAudio(this)) {
            onGranted()
            return
        }
        pendingStaffAudio = onGranted
        requestPermissions(arrayOf(midiLibraryPermission()), REQUEST_STAFF_AUDIO)
    }

    internal fun ensureGameMediaPermission(onGranted: () -> Unit) {
        val missing = mutableListOf<String>()
        if (!StaffGameBgmLibrary.canReadAudio(this)) missing.add(midiLibraryPermission())
        if (android.os.Build.VERSION.SDK_INT >= 33 && !StaffGameBgmLibrary.canReadVideo(this)) {
            missing.add(Manifest.permission.READ_MEDIA_VIDEO)
            if (android.os.Build.VERSION.SDK_INT >= 34)
                missing.add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        }
        if (missing.isEmpty()) onGranted()
        else {
            pendingGameMediaPermission = onGranted
            requestPermissions(missing.toTypedArray(), REQUEST_GAME_MEDIA_PERMISSION)
        }
    }

    private fun requestMidiLibraryPermission() {
        getSharedPreferences(AUDIO_PREFS, MODE_PRIVATE).edit()
            .putBoolean(MIDI_LIBRARY_PERMISSION_ASKED, true).apply()
        requestPermissions(arrayOf(midiLibraryPermission()), REQUEST_MIDI_LIBRARY_PERMISSION)
    }

    private fun openMidiFile() {
        if (active || stoppingAudio) return
        val asked = getSharedPreferences(AUDIO_PREFS, MODE_PRIVATE)
            .getBoolean(MIDI_LIBRARY_PERMISSION_ASKED, false)
        if (!hasMidiLibraryPermission() && !asked) {
            requestMidiLibraryPermission()
        } else showMidiLibrary()
    }

    private fun showMidiLibrary() {
        if (active || stoppingAudio || isFinishing || isDestroyed) return
        midiLibraryDialog?.dismiss()
        midiLibraryDialog = MidiLibraryDialog(
            activity = this,
            hasPermission = hasMidiLibraryPermission(),
            onPermission = { requestMidiLibraryPermission() },
            onBrowse = { openMidiDocument() },
            onScanned = { entries ->
                // Only a successful, unfiltered scan with permission can remove settings.
                if (hasMidiLibraryPermission()) {
                    midiSettingsStore.prune(entries)
                    if (midiUri != null && midiSettingsStore.last() == null) clearMidiSelection()
                }
            },
            onSelect = { entry ->
                try {
                    val saved = midiSettingsStore.find(entry.uri)
                    // Keep a previously granted SAF URI if it refers to this same MediaStore item.
                    val selectedUri = saved?.uri ?: entry.uri
                    var usableUri = selectedUri
                    val parsed = try { readMidi(selectedUri) } catch (e: Exception) {
                        if (selectedUri == entry.uri) throw e
                        usableUri = entry.uri
                        readMidi(entry.uri)
                    }
                    chooseMidiParts(pendingMidiTarget, parsed, usableUri, entry.name,
                        saved = saved?.settings)
                } catch (e: Exception) {
                    AlertDialog.Builder(this)
                        .setTitle(R.string.midi_library_open_error)
                        .setMessage(UiLanguage.text(this, e.message ?: getString(R.string.midi_library_scan_error)))
                        .setPositiveButton(android.R.string.ok) { _, _ -> showMidiLibrary() }
                        .show()
                }
            }
        ).also { it.show() }
    }

    private fun openMidiDocument() {
        if (active) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*" // Some Android providers expose .mid as application/octet-stream.
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQUEST_MIDI_OPEN)
    }

    @Deprecated("Using platform Activity result for compatibility with current Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (backups.result(requestCode, resultCode, data?.data)) return
        if (requestCode != REQUEST_MIDI_OPEN || resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val parsed = readMidi(uri)
            // Do not destroy the last valid selection if the new MIDI is corrupt.
            // Keep the current saved selection until new parts are confirmed.
            chooseMidiParts(pendingMidiTarget, parsed, uri, midiDisplayName(uri))
        } catch (e: Exception) {
            showMonitorError("MIDIの読込に失敗: ${e.message}")
        }
    }

    private fun midiDisplayName(uri: Uri): String {
        return try {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            } ?: uri.lastPathSegment.orEmpty()
        } catch (_: Exception) { uri.lastPathSegment.orEmpty() }
    }

    private fun readMidi(uri: Uri): MidiScore {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        contentResolver.openInputStream(uri)?.use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                require(bytes.size() + n <= 8 * 1024 * 1024) { "MIDIファイルは8MB以内にしてください" }
                bytes.write(buffer, 0, n)
            }
        } ?: error("ファイルを開けません")
        return MidiScore.parse(bytes.toByteArray())
    }

    private fun stopMidiPartPreview() {
        midiPartPreviewPlayer?.stop()
        midiPartPreviewPlayer = null
    }

    private fun chooseMidiParts(target: OutputTarget, source: MidiScore? = midiSource,
                                uri: Uri? = midiUri, filename: String = midiFileName,
                                saved: MidiFileSettings? = midiSettingsStore.find(uri)?.settings,
                                preferredParts: Set<Int> = saved?.parts ?: emptySet(),
                                preferredBoosted: Set<Int> = saved?.boosted ?: emptySet(),
                                preferredBoostDb: Int = saved?.boostDb ?: MidiScore.DEFAULT_BOOST_DB) {
        if (active) return
        var chosenSource = source?.restoreOctaves(saved) ?: return
        var ceilingKey = saved?.ceilingKey ?: 83
        stopMidiPartPreview()
        val states = IntArray(chosenSource.parts.size) {
            val id = chosenSource.parts[it].id
            if (id !in preferredParts) 0 else if (id in preferredBoosted) 2 else 1
        }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(6), dp(14), dp(4))
        }
        var boostDb = preferredBoostDb.coerceIn(MidiScore.MIN_BOOST_DB, MidiScore.MAX_BOOST_DB)
        var nextButton: Button? = null
        val bulkOctave = Button(this).apply { setText(R.string.midi_octave_all) }
        fun hasPitchedSelection() = chosenSource.parts.indices.any { index ->
            states[index] != 0 && chosenSource.parts[index].channel != 9
        }
        val refreshChecks = mutableListOf<() -> Unit>()
        val previewButtons = mutableListOf<Button>()
        val previewVelocityCheck = CheckBox(this).apply {
            setText(R.string.midi_part_preview_velocity)
            textSize = 14f
            isChecked = getSharedPreferences(AUDIO_PREFS, MODE_PRIVATE)
                .getBoolean(MIDI_PREVIEW_VELOCITY, true)
            setPadding(dp(14), 0, dp(14), 0)
        }
        val boostColor = if (UiTheme.isDark(this)) Color.rgb(255, 100, 100) else Color.rgb(210, 40, 40)
        for ((index, part) in chosenSource.parts.withIndex()) {
            val partCaption = getString(R.string.part_range_caption, part.channel + 1, part.name, part.count,
                part.maxChord, part.velocityMean, MidiScore.keyLabel(part.originalRange.first),
                MidiScore.keyLabel(part.originalRange.last))
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
            }
            // Center the checkbox itself, not the combined checkbox/badge stack.
            // Reserve symmetric vertical space for the transient badge without shifting the row.
            val checkColumn = FrameLayout(this).apply {
                minimumWidth = dp(64)
            }
            val boost = TextView(this).apply {
                text = "Boost!!"
                textSize = 20f
                includeFontPadding = false
                setSingleLine(true)
                gravity = Gravity.CENTER
                setTextColor(boostColor)
                setTypeface(typeface, Typeface.BOLD)
                visibility = View.INVISIBLE
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val check = CheckBox(this).apply {
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(0, 0, 0, 0)
                gravity = Gravity.CENTER
            }
            val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            boost.measure(unspecified, unspecified)
            val checkWidth = check.buttonDrawable?.intrinsicWidth?.takeIf { it > 0 } ?: dp(32)
            val drawableHeight = check.buttonDrawable?.intrinsicHeight?.takeIf { it > 0 } ?: dp(32)
            val checkHeight = maxOf(dp(40), drawableHeight)
            // Badge may occupy the checkbox's empty top padding, but not its visible glyph.
            val columnHeight = maxOf(dp(48), checkHeight, drawableHeight + 2 * boost.measuredHeight)
            checkColumn.addView(check, FrameLayout.LayoutParams(
                checkWidth, checkHeight, Gravity.CENTER))
            checkColumn.addView(boost, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL))
            row.addView(checkColumn, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, columnHeight))
            val caption = TextView(this).apply {
                text = partCaption
                textSize = 14f
                setTextColor(ink)
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(caption, LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val hideBoost = Runnable { boost.visibility = View.INVISIBLE }
            fun updateCheck() {
                val state = states[index]
                check.isChecked = state != 0
                check.buttonTintList = ColorStateList.valueOf(when (state) {
                    2 -> boostColor
                    1 -> blue
                    else -> muted
                })
                val oct = chosenSource.partOctaves[part.id] ?: 0
                // Sort only the displayed offsets. Playback uses the original band order.
                val bandPrefix = chosenSource.bandMoves[part.id]
                    ?.filter { it != 0 }
                    ?.sortedByDescending { kotlin.math.abs(it) }
                    ?.takeIf { it.isNotEmpty() }
                    ?.joinToString("/", postfix = " Oct.")
                val display = if (bandPrefix == null) octaveCaption(partCaption, oct)
                    else "$bandPrefix  $partCaption"
                caption.text = if (part.bands.size < 2) display else {
                    val range = MidiScore.keyLabel(part.originalRange.last) + "/" +
                        MidiScore.keyLabel(part.originalRange.first)
                    val at = display.lastIndexOf(range)
                    android.text.SpannableString(display).apply {
                        val purple = if (UiTheme.isDark(this@MainActivity)) Color.rgb(213, 161, 255)
                            else Color.rgb(117, 40, 171)
                        if (bandPrefix != null) setSpan(android.text.style.ForegroundColorSpan(purple),
                            0, bandPrefix.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        if (at >= 0) setSpan(android.text.style.ForegroundColorSpan(purple),
                            at, at + range.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
                check.contentDescription = caption.text.toString() + when (state) {
                    2 -> " / Boost +${boostDb}dB"
                    1 -> " / ON"
                    else -> " / OFF"
                }
            }
            fun cycleCheck() {
                states[index] = (states[index] + 1) % 3
                updateCheck()
                nextButton?.isEnabled = hasPitchedSelection()
                bulkOctave.isEnabled = hasPitchedSelection()
                boost.removeCallbacks(hideBoost)
                boost.visibility = if (states[index] == 2) View.VISIBLE else View.INVISIBLE
                if (states[index] == 2) boost.postDelayed(hideBoost, 1000L)
            }
            updateCheck()
            refreshChecks.add { updateCheck() }
            check.setOnClickListener { cycleCheck() }
            caption.setOnClickListener { cycleCheck() }
            if (part.channel != 9) caption.onOctaveHold {
                val choices = chosenSource.octaveChoices(part.id)
                val current = if (part.id in chosenSource.bandMoves) Int.MIN_VALUE else chosenSource.partOctaves[part.id] ?: 0
                AlertDialog.Builder(this).setTitle("Ch${part.channel + 1}  ${part.name}")
                    .setSingleChoiceItems(choices.map { octaveLabel(it) }.toTypedArray(),
                        choices.indexOf(current)) { dialog, which ->
                        val value = choices[which]
                        if (value != current) {
                            stopMidiPartPreview()
                            previewButtons.forEach { it.text = "▶"; it.isSelected = false }
                            chosenSource = chosenSource.setOctaveFor(setOf(part.id), value)
                            updateCheck()
                        }
                        dialog.dismiss()
                    }.setNegativeButton(android.R.string.cancel, null).show()
            }
            val playButton = Button(this).apply {
                text = "▶"
                textSize = 14f
                isAllCaps = false
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(0, 0, 0, 0)
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                contentDescription = getString(R.string.midi_part_preview_desc, partCaption)
            }
            row.addView(playButton, LinearLayout.LayoutParams(dp(48), dp(48)))
            previewButtons.add(playButton)
            playButton.setOnClickListener {
                if (midiPartPreviewPlayer != null && playButton.text.toString() == "■") {
                    stopMidiPartPreview()
                    playButton.text = "▶"
                    playButton.isSelected = false
                } else {
                    stopMidiPartPreview()
                    previewButtons.forEach { it.text = "▶"; it.isSelected = false }
                    val player = MidiPartPreviewPlayer(applicationContext)
                    midiPartPreviewPlayer = player
                    playButton.text = "■"
                    playButton.isSelected = true
                    player.play(chosenSource, part.id, previewVelocityCheck.isChecked) { error ->
                        runOnUiThread {
                            if (midiPartPreviewPlayer === player) {
                                midiPartPreviewPlayer = null
                                playButton.text = "▶"
                                playButton.isSelected = false
                                if (error != null) Toast.makeText(this,
                                    UiLanguage.text(this, "MIDI試聴に失敗: ${error.message}"), Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
            }
            list.addView(row)
        }
        previewVelocityCheck.setOnCheckedChangeListener { _, _ ->
            // Restart the currently auditioned part with the new native MIDI velocities.
            val current = previewButtons.firstOrNull { it.isSelected }
            if (current != null && midiPartPreviewPlayer != null) {
                stopMidiPartPreview()
                current.text = "▶"
                current.isSelected = false
                current.performClick()
            }
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = false
            addView(list)
        }
        bulkOctave.isEnabled = hasPitchedSelection()
        bulkOctave.setOnClickListener {
            val ids = chosenSource.parts.filterIndexed { index, part ->
                states[index] != 0 && part.channel != 9
            }.mapTo(linkedSetOf()) { it.id }
            if (ids.isEmpty()) return@setOnClickListener
            val choices = chosenSource.bulkChoices(ids)
            val common = if (ids.any { it in chosenSource.bandMoves }) null else ids.map { chosenSource.partOctaves[it] ?: 0 }.distinct().singleOrNull()
            fun applyOctaves(next: MidiScore) {
                if (next === chosenSource) return
                stopMidiPartPreview()
                previewButtons.forEach { it.text = "▶"; it.isSelected = false }
                chosenSource = next
                refreshChecks.forEach { it() }
            }
            val split = CheckBox(this).apply {
                textSize = 14f
                val option = getString(R.string.part_band_option)
                val start = option.indexOf('\n').let { if (it >= 0) it + 1 else option.indexOf('（') }
                text = if (start < 0) option else {
                    val note = label("", 12f, color = muted)
                    android.text.SpannableString(option).apply {
                        val flags = android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        setSpan(android.text.style.AbsoluteSizeSpan(note.textSize.toInt()), start, length, flags)
                        setSpan(android.text.style.TypefaceSpan(note.typeface ?: Typeface.DEFAULT), start, length, flags)
                        setSpan(android.text.style.ForegroundColorSpan(note.currentTextColor), start, length, flags)
                    }
                }
                isChecked = chosenSource.splitEnabled
            }
            var low = chosenSource.minimumCeiling(ids, split.isChecked)
            val panel = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(8), dp(18), dp(4))
            }
            val dialog = AlertDialog.Builder(this).setTitle(R.string.midi_octave_all)
                .setView(ScrollView(this).apply { addView(panel) })
                .setNegativeButton(android.R.string.cancel, null).create()
            panel.addView(label(getString(R.string.part_limit_title), 14f, true))
            val pitchRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val down = Button(this).apply { text = "−" }
            val up = Button(this).apply { text = "+" }
            val pitchText = label("", 20f, true, blue).apply { gravity = Gravity.CENTER }
            pitchRow.addView(down, LinearLayout.LayoutParams(dp(60), dp(48)))
            pitchRow.addView(pitchText, LinearLayout.LayoutParams(0, -2, 1f))
            pitchRow.addView(up, LinearLayout.LayoutParams(dp(60), dp(48)))
            panel.addView(pitchRow)
            val slider = SeekBar(this).apply {
                max = 127 - low
                progress = ceilingKey.coerceAtLeast(low) - low
                isEnabled = max > 0
            }
            fun refreshPitch() {
                val key = low + slider.progress
                pitchText.text = MidiScore.keyLabel(key)
                slider.contentDescription = getString(R.string.part_limit_title) + " " + pitchText.text
                down.isEnabled = key > low
                up.isEnabled = key < 127
            }
            slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) = refreshPitch()
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
            down.setOnClickListener { slider.incrementProgressBy(-1) }
            up.setOnClickListener { slider.incrementProgressBy(1) }
            refreshPitch()
            panel.addView(slider, LinearLayout.LayoutParams(-1, dp(40)))
            panel.addView(split)
            split.setOnCheckedChangeListener { _, enabled ->
                val key = low + slider.progress
                low = chosenSource.minimumCeiling(ids, enabled)
                slider.max = 127 - low
                slider.progress = key.coerceAtLeast(low) - low
                slider.isEnabled = slider.max > 0
                refreshPitch()
            }
            panel.addView(Button(this).apply {
                setText(R.string.part_limit_action)
                setOnClickListener {
                    val limit = low + slider.progress
                    val next = chosenSource.lowerToCeiling(ids, limit, split.isChecked)
                    ceilingKey = limit
                    val count = ids.count { next.partOctaves[it] != chosenSource.partOctaves[it] ||
                        next.bandMoves[it] != chosenSource.bandMoves[it] }
                    applyOctaves(next)
                    dialog.dismiss()
                    Toast.makeText(this@MainActivity, getString(R.string.part_limit_result,
                        MidiScore.keyLabel(limit), count), Toast.LENGTH_SHORT).show()
                }
            })
            panel.addView(label(getString(R.string.part_octave_uniform), 14f, true).apply {
                setPadding(0, dp(12), 0, dp(4))
            })
            for (value in choices) {
                panel.addView(android.widget.RadioButton(this).apply {
                    text = octaveLabel(value)
                    isChecked = value == common
                    setOnClickListener {
                        applyOctaves(chosenSource.setOctaveFor(ids, value))
                        dialog.dismiss()
                    }
                }, LinearLayout.LayoutParams(-1, dp(48)))
            }
            dialog.show()
        }
        fun maxListHeight() = minOf(dp(444),
            ((resources.displayMetrics.heightPixels * 0.672f).toInt() - dp(160)).coerceAtLeast(dp(96)),
            dp(10 + chosenSource.parts.size * 72))
        val boostValue = label("+$boostDb dB", 14f, true, boostColor).apply {
            gravity = Gravity.END
            setSingleLine(true)
        }
        val boostControls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(6), dp(14), 0)
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(label(getString(R.string.midi_part_boost_amount), 14f),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(boostValue, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(8)
                })
            })
            addView(SeekBar(this@MainActivity).apply {
                max = MidiScore.MAX_BOOST_DB - MidiScore.MIN_BOOST_DB
                progress = boostDb - MidiScore.MIN_BOOST_DB
                contentDescription = getString(R.string.midi_part_boost_amount) + " +$boostDb dB"
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        boostDb = progress + MidiScore.MIN_BOOST_DB
                        boostValue.text = "+$boostDb dB"
                        seekBar?.contentDescription = getString(R.string.midi_part_boost_amount) + " +$boostDb dB"
                        refreshChecks.forEach { it() }
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(getString(R.string.part_range_notice), 12f, color = muted).apply {
                setPadding(dp(14), dp(6), dp(14), 0)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT))
            if (chosenSource.parts.any { it.channel == 9 }) addView(label(getString(R.string.midi_percussion_notice), 12f, color = muted).apply {
                setPadding(dp(14), dp(4), dp(14), 0)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(boostControls, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(previewVelocityCheck, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(bulkOctave, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(scroll, LinearLayout.LayoutParams(-1, -2))
        }
        // On short displays the controls and rows must share the available height.
        // Reuse the same controls so selections and any active preview survive rotation.
        val arrange: () -> Unit = {
            val compact = scoreLandscape || resources.configuration.screenHeightDp < 600
            val parent = if (compact) list else content
            val oldParent = header.parent as? LinearLayout
            val oldOffset = scroll.scrollY - if (oldParent === list) header.height else 0
            if (oldParent !== parent) {
                oldParent?.removeView(header)
                parent.addView(header, 0, LinearLayout.LayoutParams(-1, -2))
            }
            scroll.layoutParams = LinearLayout.LayoutParams(-1, if (compact) -2 else maxListHeight(), 1f)
            if (oldParent != null && oldParent !== parent) {
                scroll.post {
                    if (header.parent === parent) {
                        val offset = if (compact) header.height else 0
                        scroll.scrollTo(0, if (oldOffset > 0) oldOffset + offset else 0)
                    }
                }
            }
        }
        arrange()
        fun snapshotParts(): MidiFileSettings {
            val chosen = chosenSource.parts.filterIndexed { index, _ -> states[index] != 0 }
                .mapTo(linkedSetOf()) { it.id }
            val boosted = chosenSource.parts.filterIndexed { index, _ -> states[index] == 2 }
                .mapTo(linkedSetOf()) { it.id }
            return MidiFileSettings.forPartSelection(saved, chosenSource, filename, chosen,
                boosted, 0, boostDb).copy(partOctaves = chosenSource.partOctaves,
                bandMoves = chosenSource.bandMoves, splitEnabled = chosenSource.splitEnabled, ceilingKey = ceilingKey)
        }
        var partSavedOnExit = false
        fun savePartsOnExit(): MidiFileSettings {
            val snapshot = snapshotParts()
            if (!partSavedOnExit) {
                getSharedPreferences(AUDIO_PREFS, MODE_PRIVATE).edit()
                    .putBoolean(MIDI_PREVIEW_VELOCITY, previewVelocityCheck.isChecked).apply()
                saveMidiSelection(chosenSource, uri, snapshot)
                partSavedOnExit = true
            }
            return snapshot
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        fun partAction(caption: String, weight: Float) =
            Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                text = caption
                isAllCaps = false
                setTextColor(android.content.res.ColorStateList(
                    arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                    intArrayOf(muted, blue)))
                gravity = Gravity.CENTER
                minWidth = 0
                minimumWidth = 0
                minHeight = dp(48)
                setPadding(dp(2), dp(3), dp(2), dp(3))
                setSingleLine(false)
                maxLines = 3
                setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                actions.addView(this, LinearLayout.LayoutParams(0, -2, weight))
            }
        val cancelParts = partAction(UiLanguage.text(this, "キャンセル"), 1f)
        val resetAll = partAction(when (resources.configuration.locales[0].language) {
            "ja" -> "Oct.全リセット"
            "zh" -> "重設所有\n八度調整"
            else -> "Reset all\noctave shifts"
        }, 1.46f)
        val details = partAction(getString(R.string.midi_octave_loop_next), 1f)
        nextButton = details
        content.addView(actions, LinearLayout.LayoutParams(-1, -2))
        val partDialog = AlertDialog.Builder(this)
            .setTitle(UiLanguage.text(this, "MIDI再生パートを選択"))
            .setView(content)
            .setOnCancelListener { savePartsOnExit() }
            .setOnDismissListener {
                if (resizeParts === arrange) resizeParts = null
                if (!partSavedOnExit) savePartsOnExit()
                stopMidiPartPreview()
            }
            .create()
        cancelParts.setOnClickListener { partDialog.cancel() }
        resetAll.setOnClickListener {
            val original = chosenSource.withPartOctaves(emptyMap(), emptyMap(), chosenSource.splitEnabled)
            if (original !== chosenSource) {
                stopMidiPartPreview()
                previewButtons.forEach { it.text = "▶"; it.isSelected = false }
                chosenSource = original
                refreshChecks.forEach { it() }
            }
        }
        details.setOnClickListener {
                val snapshot = savePartsOnExit()
                partDialog.dismiss()
                val chosen = snapshot.parts
                val boosted = snapshot.boosted
                try {
                    require(hasPitchedSelection()) { getString(R.string.midi_pitched_required) }
                    // Validate selected parts at original pitch before opening octave settings.
                    chosenSource.prepare(chosen, restMode, boostedParts = boosted, boostDb = boostDb)
                    showMidiSettings(target, chosenSource, uri, filename, chosen,
                        boosted, snapshot.boostDb, snapshot.loop, snapshot.ceilingKey, snapshot.drumDb)
                } catch (e: Exception) {
                    AlertDialog.Builder(this).setTitle(UiLanguage.text(this, "MIDIパートの確認"))
                        .setMessage(UiLanguage.text(this, e.message ?: "パートを選択できませんでした"))
                        .setPositiveButton(UiLanguage.text(this, "パート選択に戻る")) { _, _ ->
                            chooseMidiParts(target, chosenSource, uri, filename,
                                snapshot, chosen, boosted, snapshot.boostDb)
                        }
                        .setOnCancelListener {
                            chooseMidiParts(target, chosenSource, uri, filename,
                                snapshot, chosen, boosted, snapshot.boostDb)
                        }
                        .show()
                }
        }
        partDialog.show()
        resizeParts = arrange
        nextButton?.isEnabled = hasPitchedSelection()
    }

    /** One settings screen for both newly selected and previously saved MIDI files. */
    private fun showMidiSettings(target: OutputTarget, source: MidiScore, uri: Uri?,
                                 filename: String, chosen: Set<Int>,
                                 boosted: Set<Int>, boostDb: Int, initialLoop: MidiLoop?, ceilingKey: Int = midiCeilingKey,
                                 initialDrumDb: Int = midiDrumDb) {
        var drumDb = initialDrumDb.coerceIn(-30, 0)
        val controls = MidiLoopControls(source, chosen, initialLoop)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(8), dp(22), dp(0))
            addView(label("${filename.ifBlank { getString(R.string.midi_saved_file) }}\n" +
                "${chosen.size}パート選択済み", 15f))
            addMidiVelocityVolumeSetting(this) { controls.onVelocityChanged() }
            if (source.parts.any { it.channel == 9 && it.id in chosen }) {
                val title = when (resources.configuration.locales[0].language) {
                    "ja" -> "Ch10（打楽器）の音量補正"
                    "zh" -> "Ch10（打擊樂器）音量調整"
                    else -> "Ch10 percussion volume adjustment"
                }
                val level = label("${title}：$drumDb dB", 14f, true)
                add(this, level, 8)
                add(this, SeekBar(this@MainActivity).apply {
                    max = 30
                    progress = 30 + drumDb
                    contentDescription = title
                    stateDescription = "$drumDb dB"
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                            drumDb = value - 30
                            level.text = "${title}：$drumDb dB"
                            bar?.stateDescription = "$drumDb dB"
                        }
                        override fun onStartTrackingTouch(bar: SeekBar?) {}
                        override fun onStopTrackingTouch(bar: SeekBar?) {}
                    })
                }, 1)
            }
            addMidiChordPresenceSetting(this)
            addView(controls.view)
        }
        val panel = midiSettingsPanel(content)
        val dialog = AlertDialog.Builder(this)
            .setTitle(UiLanguage.text(this, "MIDIの設定"))
            .setView(panel)
            .create()
        var settingsSavedOnExit = false
        fun saveSettingsOnExit(compiled: MidiPlaybackPlan? = null): MidiFileSettings {
            val snapshot = MidiFileSettings(filename, chosen, boosted.intersect(chosen),
                0, controls.selection(), boostDb = boostDb, partOctaves = source.partOctaves,
                bandMoves = source.bandMoves, splitEnabled = source.splitEnabled, ceilingKey = ceilingKey, drumDb = drumDb)
            if (!settingsSavedOnExit) {
                saveMidiSelection(source, uri, snapshot, compiled)
                settingsSavedOnExit = true
            }
            return snapshot
        }
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions.add("パートを選び直す" to {
            val snapshot = saveSettingsOnExit()
            controls.stop()
            dialog.dismiss()
            chooseMidiParts(target, source, uri, filename, snapshot)
        })
        actions.add("別のMIDIを選択" to {
            saveSettingsOnExit()
            controls.stop()
            dialog.dismiss()
            openMidiFile()
        })
        actions.add("この設定で開始" to {
            try {
                val loop = controls.selection()
                val compiled = source.prepare(chosen, restMode, 0, boosted, loop, boostDb)
                saveSettingsOnExit(compiled)
                controls.stop()
                dialog.dismiss()
                startPreparedMidi(target)
            } catch (e: Exception) {
                Toast.makeText(this, UiLanguage.text(this, e.message ?: getString(R.string.midi_library_open_error)), Toast.LENGTH_LONG).show()
            }
        })
        addMidiSettingsActions(panel, actions)
        dialog.setOnCancelListener { saveSettingsOnExit() }
        dialog.setOnDismissListener {
            if (!settingsSavedOnExit) saveSettingsOnExit()
            controls.stop()
        }
        dialog.show()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
    }

    /** Save the editable selection independently of starting conversion. A newly
     * opened percussion-only/empty draft is saved per file but does not replace
     * the last active MIDI. An invalid draft for the current file is editable
     * again through part selection, never through Start. */
    private fun saveMidiSelection(source: MidiScore, uri: Uri?, settings: MidiFileSettings,
                                  compiled: MidiPlaybackPlan? = null) {
        val hasPitched = source.parts.any { it.id in settings.parts && it.channel != 9 }
        val currentUri = midiUri
        val sameSelection = source === midiSource || (uri != null && currentUri != null &&
            (uri == currentUri || MidiLibrary.sameFile(this, currentUri, uri)))
        val makeLast = hasPitched || sameSelection
        if (uri != null) midiSettingsStore.save(uri, settings, makeLast = makeLast)
        if (!makeLast) return
        midiLoop = settings.loop
        legacyMidiLoopBars = settings.legacyBars
        midiSource = source
        midiUri = uri
        midiFileName = settings.filename
        midiPlan = compiled
        midiPlanRestMode = if (compiled != null) restMode else null
        midiChosenParts = settings.parts.toSet()
        midiBoostedParts = settings.boosted.intersect(settings.parts)
        midiDrumDb = settings.drumDb
        midiCeilingKey = settings.ceilingKey
        midiPartBoostDb = settings.boostDb
    }

    private fun startPreparedMidi(target: OutputTarget) {
        try {
            val source = midiSource ?: error("MIDIの再生パートを選択してください")
            val compiled = if (midiPlan != null && midiPlanRestMode == restMode &&
                               midiPlan!!.boostedParts == midiBoostedParts &&
                               midiPlan!!.boostDb == midiPartBoostDb) midiPlan!!
                           else source.prepare(midiChosenParts, restMode, 0, midiBoostedParts, midiLoop, midiPartBoostDb)
            midiPlan = compiled
            midiPlanRestMode = restMode
            requestMicThenBegin(target, directMic = false, midiMode = true)
        } catch (e: Exception) {
            AlertDialog.Builder(this).setTitle(UiLanguage.text(this, "MIDIの再生準備に失敗"))
                .setMessage(UiLanguage.text(this, e.message ?: "MIDIの設定を確認してください"))
                .setPositiveButton(UiLanguage.text(this, "パート選択に戻る")) { _, _ -> chooseMidiParts(target) }
                .setNegativeButton(UiLanguage.text(this, "MIDI設定に戻る")) { _, _ ->
                    showSavedMidiSettings(target)
                }
                .setOnCancelListener { showSavedMidiSettings(target) }
                .show()
        }
    }

    private fun savedMidiLoop(source: MidiScore): MidiLoop? =
        midiLoop ?: legacyMidiLoopBars?.let { source.legacyBarLoop(it.first, it.second) }

    private fun clearMidiSelection() {
        midiUri = null
        midiSource = null
        midiPlan = null
        midiPlanRestMode = null
        midiLoop = null
        legacyMidiLoopBars = null
        midiFileName = ""
        midiChosenParts = emptySet()
        midiBoostedParts = emptySet()
        midiDrumDb = 0
        midiCeilingKey = 83
        midiPartBoostDb = MidiScore.DEFAULT_BOOST_DB
    }

    private fun restoreMidiSelection() {
        val record = midiSettingsStore.last() ?: return
        val settings = record.settings
        midiUri = record.uri
        midiLoop = settings.loop
        legacyMidiLoopBars = settings.legacyBars
        midiFileName = settings.filename
        midiChosenParts = settings.parts
        midiBoostedParts = settings.boosted
        midiDrumDb = settings.drumDb
        midiCeilingKey = settings.ceilingKey
        midiPartBoostDb = settings.boostDb
        // Rebuild the precompiled note plan only when a MIDI button is pressed.
    }

    /** Start from this button, or stop here without scrolling elsewhere. */
    private fun toggleMicButton(target: OutputTarget, directMic: Boolean) {
        if (active) {
            if (activeVoiceMode && activeOutputTarget == target &&
                activeDirectMic == directMic && !activeMidiMode)
                stopAudio()
            return
        }
        if (!stoppingAudio) requestMicThenBegin(target, directMic)
    }

    private fun requestMicThenBegin(target: OutputTarget, directMic: Boolean = false,
                                    midiMode: Boolean = false) {
        if (active) return
        speakerWarningShown = false
        // Detect attached outputs BEFORE opening a live feedback path.
        if (target == OutputTarget.ANDROID && !AudioOutputSafety.hasConnectedExternalOutput(this)) {
            AlertDialog.Builder(this)
                .setTitle(UiLanguage.text(this, "ハウリングに注意"))
                .setMessage(UiLanguage.text(this, "外部スピーカーやイヤホンの接続が確認できません。スマホの内蔵スピーカーから出る音をマイクが拾うと、強いハウリングが起こる場合があります。音量を下げ、マイクとスピーカーを離してください。\n\nこのまま開始しますか？"))
                .setNegativeButton(UiLanguage.text(this, "キャンセル"), null)
                .setPositiveButton(UiLanguage.text(this, "注意して開始")) { _, _ ->
                    speakerWarningShown = true
                    proceedMicStart(target, directMic, midiMode)
                }
                .show()
        } else proceedMicStart(target, directMic, midiMode)
    }

    private fun proceedMicStart(target: OutputTarget, directMic: Boolean,
                                midiMode: Boolean = false) {
        pendingTarget = target
        pendingDirectMic = directMic
        pendingMidiMode = midiMode
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            begin(voiceMode = true, target = target, directMic = directMic,
                midiMode = midiMode)
        } else {
            pendingMicStart = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 100)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_AUTO_PITCH_MIC) {
            val pending = autoPitchPermissionPending
            autoPitchPermissionPending = false
            if (pending) autoPitchDialog?.let { dialog ->
                if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startAutoPitchCount(dialog)
                else autoPitchFailed(dialog)
            }
            return
        }
        if (requestCode == REQUEST_STAFF_AUDIO) {
            val callback = pendingStaffAudio
            pendingStaffAudio = null
            if (StaffGameBgmLibrary.canReadAudio(this)) callback?.invoke()
            else Toast.makeText(this, R.string.staff_audio_permission_note, Toast.LENGTH_LONG).show()
            return
        }
        if (requestCode == REQUEST_GAME_MEDIA_PERMISSION) {
            val callback = pendingGameMediaPermission
            pendingGameMediaPermission = null
            if (StaffGameBgmLibrary.canReadAudio(this) || StaffGameBgmLibrary.canReadVideo(this)) callback?.invoke()
            else Toast.makeText(this, R.string.staff_bgm_permission, Toast.LENGTH_LONG).show()
            return
        }
        if (requestCode == REQUEST_MIDI_LIBRARY_PERMISSION) {
            showMidiLibrary()
            return
        }
        if (requestCode == 102) {
            val callback = pendingEditorMicPermission
            pendingEditorMicPermission = null
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) callback?.invoke()
            else Toast.makeText(this, UiLanguage.text(this, "楽譜録音にはマイクの許可が必要です"), Toast.LENGTH_LONG).show()
            return
        }
        if (requestCode == 100 && pendingMicStart) {
            pendingMicStart = false
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                begin(voiceMode = true, target = pendingTarget, directMic = pendingDirectMic,
                    midiMode = pendingMidiMode)
            } else {
                showMonitorError("マイク権限がないため音声変換できません。設定から許可してください。")
            }
        }
    }

    private fun updateNoiseGateThresholdLabel() {
        if (::noiseGateThresholdLabel.isInitialized) {
            noiseGateThresholdLabel.text = getString(R.string.gate_threshold_value,
                noiseGateThresholdPercent)
        }
    }

    private fun begin(voiceMode: Boolean, target: OutputTarget,
                      directMic: Boolean = false, midiMode: Boolean = false,
                      confirmedAutoOctavesDown: Int? = null,
                      confirmedAutoPartOctavesDown: Map<Int, Int>? = null) {
        if (active || stoppingAudio) return
        var selectedMidi = if (midiMode) midiPlan ?: error("MIDIの再生パートを選択してください") else null
        var score = if (directMic) emptyList() else if (selectedMidi != null) ScoreParser.parse("C4")
                    else try { parseMainScore() }
                    catch (e: Exception) {
                        scoreInput.error = UiLanguage.text(this, e.message.orEmpty())
                        return
                    }
        val bpm = currentBpm
        val voiceEngine = if (selectedMidi != null) VoiceEngine.IMPROVED else
            VoiceEngine.entries[voiceEngineSpinner.selectedItemPosition.coerceIn(0, VoiceEngine.entries.lastIndex)]
        val gate = noiseGateCheck.isChecked
        val useUsb = pcUsbCheck.isChecked
        val pcHost = if (useUsb) USB_HOST else pcHostInput.text.toString().trim()
        if (target == OutputTarget.PC && !useUsb && (pcHost.isBlank() || pcHost == DEFAULT_PC_PREFIX)) {
            pcHostInput.requestFocus()
            pcHostInput.error = getString(R.string.pc_wifi_required)
            return
        }
        try {
            if (autoPitchDialog != null) return
            val effectiveRange = if (autoPitchEnabled && voiceMode && !directMic) {
                val bounds = if (selectedMidi != null) {
                    midiSource?.selectedPitchBounds(midiChosenParts, 0)
                } else {
                    val pitches = score.mapNotNull { it.frequency }
                    if (pitches.isEmpty()) null else pitches.minOrNull()!! to pitches.maxOrNull()!!
                }
                if (bounds == null) {
                    showMonitorError(getString(R.string.auto_pitch_no_notes))
                    return
                }
                val referenceHz = requireNotNull(autoPitchHz)
                val requiredUpper = AutoPitchRange.requiredUpper(referenceHz, bounds.second)
                // Stay inside the existing score octave range and the MIDI octave setting (-2..0).
                val maxDown = if (selectedMidi != null) {
                    var allowed = 2
                    val lowestMidiHz = 440.0 * Math.pow(2.0, -69.0 / 12.0)
                    while (allowed > 0 && AutoPitchRange.loweredHz(bounds.first, allowed) < lowestMidiHz * (1.0 - 1e-10)) allowed--
                    allowed
                } else score.filter { it.frequency != null }.minOf { it.label.last().digitToInt() - 1 }
                if (confirmedAutoOctavesDown == null && confirmedAutoPartOctavesDown == null && requiredUpper > 15.0) {
                    val down = AutoPitchRange.suggestedDownOctaves(referenceHz, bounds.second, maxDown)
                    if (selectedMidi != null) {
                        val source = requireNotNull(midiSource)
                        val partBounds = source.selectedPartPitchBounds(midiChosenParts, 0)
                        val partDown = AutoPitchRange.suggestedMidiPartDown(referenceHz, partBounds, 0)
                        val overLimitParts = partBounds.mapNotNull { partBounds ->
                            val ratio = AutoPitchRange.requiredUpper(referenceHz, partBounds.highHz)
                            if (ratio <= 15.0) null else {
                                val part = partBounds.part
                                val note = MidiPlaybackNote(0, partBounds.highPitch, 0L, 0L)
                                val reduction = partDown[part.id] ?: 0
                                val line = getString(R.string.auto_pitch_octave_part_line,
                                    part.channel + 1, part.name, part.track + 1, note.label, ratio)
                                if (reduction > 0) line
                                else line + "\n" + getString(R.string.auto_pitch_octave_part_no_reduction)
                            }
                        }
                        val partDetails = "\n\n" + getString(R.string.auto_pitch_octave_parts_header) +
                            "\n" + overLimitParts.joinToString("\n")
                        val actions = ArrayList<Pair<String, () -> Unit>>()
                        if (down > 0) {
                            val after = AutoPitchRange.requiredUpper(referenceHz, AutoPitchRange.loweredHz(bounds.second, down))
                            val caption = getString(R.string.auto_pitch_octave_lower_all, down, after) +
                                if (after > 15.0) "\n" + getString(R.string.auto_pitch_octave_still_over) else ""
                            actions.add(caption to {
                                begin(voiceMode, target, directMic, midiMode, down)
                            })
                        }
                        if (partDown.isNotEmpty()) {
                            val shifted = requireNotNull(source.selectedPitchBounds(midiChosenParts, 0, partDown))
                            val after = AutoPitchRange.requiredUpper(referenceHz, shifted.second)
                            val caption = getString(R.string.auto_pitch_octave_lower_parts, after) +
                                if (after > 15.0) "\n" + getString(R.string.auto_pitch_octave_still_over) else ""
                            actions.add(caption to {
                                begin(voiceMode, target, directMic, midiMode, confirmedAutoPartOctavesDown = partDown)
                            })
                        }
                        actions.add(getString(R.string.auto_pitch_octave_keep) to {
                            begin(voiceMode, target, directMic, midiMode, 0)
                        })
                        val content = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(20), dp(12), dp(20), dp(8))
                            addView(label(getString(R.string.auto_pitch_octave_midi_message, requiredUpper) + partDetails, 15f))
                        }
                        val scroll = ScrollView(this).apply { addView(content) }
                        // The settings screen saved the current MIDI before calling begin().
                        // Return to part selection with that original (not auto-transposed) snapshot.
                        val selection = MidiFileSettings(midiFileName, midiChosenParts,
                            midiBoostedParts, 0, midiLoop, legacyMidiLoopBars,
                            boostDb = midiPartBoostDb, partOctaves = source.partOctaves,
                bandMoves = source.bandMoves, splitEnabled = source.splitEnabled, ceilingKey = midiCeilingKey, drumDb = midiDrumDb)
                        val uri = midiUri
                        val returnToParts = {
                            chooseMidiParts(target, source, uri, selection.filename, selection)
                        }
                        val dialog = AlertDialog.Builder(this).setTitle(R.string.auto_pitch_octave_title)
                            .setView(scroll)
                            .setNegativeButton(R.string.midi_back_parts) { _, _ -> returnToParts() }
                            .setOnCancelListener { returnToParts() }
                            .create()
                        for ((caption, action) in actions) {
                            content.addView(Button(this).apply {
                                text = caption
                                isAllCaps = false
                                setOnClickListener { dialog.dismiss(); action() }
                            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                        }
                        dialog.show()
                        return
                    }
                    val partDetails = ""
                    val dialog = AlertDialog.Builder(this).setTitle(R.string.auto_pitch_octave_title)
                    if (down > 0) {
                        val after = AutoPitchRange.requiredUpper(referenceHz,
                            AutoPitchRange.loweredHz(bounds.second, down))
                        val message = getString(R.string.auto_pitch_octave_message, requiredUpper, down, after) +
                            if (after > 15.0) "\n\n" + getString(R.string.auto_pitch_octave_still_over) else ""
                        dialog.setMessage(message + partDetails)
                            .setPositiveButton(getString(R.string.auto_pitch_octave_lower, down)) { _, _ ->
                                begin(voiceMode, target, directMic, midiMode, down)
                            }
                            .setNeutralButton(UiLanguage.text(this, "キャンセル"), null)
                    } else {
                        dialog.setMessage(getString(R.string.auto_pitch_octave_unavailable, requiredUpper) + partDetails)
                            .setPositiveButton(UiLanguage.text(this, "キャンセル"), null)
                    }
                    dialog.setNegativeButton(R.string.auto_pitch_octave_keep) { _, _ ->
                        begin(voiceMode, target, directMic, midiMode, 0)
                    }.show()
                    return
                }
                val down = confirmedAutoOctavesDown ?: 0
                require(down in 0..maxDown)
                val effectiveBounds = if (confirmedAutoPartOctavesDown != null) {
                    require(selectedMidi != null && down == 0)
                    val source = requireNotNull(midiSource)
                    // Recompile from original parts; already merged notes cannot be shifted by part.
                    // Do not change the saved selection, octave, loop or cached original plan.
                    selectedMidi = source.prepare(midiChosenParts, restMode, 0,
                        midiBoostedParts, midiLoop, midiPartBoostDb, confirmedAutoPartOctavesDown)
                    requireNotNull(source.selectedPitchBounds(midiChosenParts, 0,
                        confirmedAutoPartOctavesDown))
                } else {
                    if (down > 0) {
                        val plan = selectedMidi
                        if (plan != null) selectedMidi = AutoPitchRange.lowerMidi(plan, down)
                        else score = AutoPitchRange.lowerScore(score, down)
                    }
                    AutoPitchRange.loweredHz(bounds.first, down) to AutoPitchRange.loweredHz(bounds.second, down)
                }
                AutoPitchRange.calculate(referenceHz, effectiveBounds.first, effectiveBounds.second).also {
                    lastAutoRange = it
                    refreshAutoPitchUi()
                }
            } else pitchRange
            engine.start(score, bpm, voiceMode, target, pcHost,
                voiceEngine = voiceEngine, noiseGateEnabled = gate,
                noiseGateThresholdPercent = noiseGateThresholdPercent, restMode = restMode,
                pauseScoreOnSilence = pauseScoreOnSilenceCheck.isChecked,
                maxPitchRatio = effectiveRange.maximum, minPitchRatio = effectiveRange.minimum,
                nearUnityEnabled = false, // Natural-voice priority is intentionally disabled.
                originalMonitor = if (selectedMidi != null) false else originalMonitorCheck.isChecked,
                directMic = directMic,
                midiPlan = selectedMidi?.withDrumLevel(midiDrumDb),
                cpuAffinityMode = if (cpuAffinityCheck.isChecked)
                    DspCpuAffinity.Mode.BIG else DspCpuAffinity.Mode.AUTO,
                midiVelocityVolumeEnabled = selectedMidi != null &&
                    getSharedPreferences(AUDIO_PREFS, MODE_PRIVATE).getBoolean(MIDI_VELOCITY_VOLUME, false),
                shortGapLegatoEnabled = shortGapLegatoCheck.isChecked,
                midiChordPresenceDb = midiChordPresenceDb())
            // Only PC start actions can persist the destination; edits alone and
            // Android playback must never overwrite the last applied address.
            if (target == OutputTarget.PC && !useUsb) {
                val prefs = getSharedPreferences(AUDIO_PREFS, MODE_PRIVATE)
                if (pcHost != prefs.getString(SAVED_PC_HOST, null)) {
                    prefs.edit().putString(SAVED_PC_HOST, pcHost).putBoolean(SAVED_PC_USB, false).apply()
                }
            }
            if (voiceMode && !directMic && selectedMidi == null) getSharedPreferences("utamaru_audio_settings", MODE_PRIVATE)
                .edit().putString("voice_engine", voiceEngine.name).apply()
            playingAndroidTest = !voiceMode && target == OutputTarget.ANDROID
            activeOutputTarget = target
            activeVoiceMode = voiceMode
            activeDirectMic = directMic
            activeMidiMode = midiMode
            stoppingAudio = false
            if (target == OutputTarget.PC) speakerWarningShown = false
            lastAudioError = null
            shownPerfRevision = -1
            inputDetectionInfo.text = if (voiceMode) "音声入力: 検出なし" else "音声入力: —"
            showMonitor(if (selectedMidi != null) "MIDI音程変換起動中…（${selectedMidi.partCount}パート / 最大${selectedMidi.peakVoices}和音）" else
                if (directMic) UiLanguage.text(this, "生マイクを起動中…（音程変換なし）") else
                UiLanguage.text(this, "起動中…  |  ${score.size}音  |  ${formatScoreBpm(bpm)} BPM  |  音質: ${UiLanguage.text(this, voiceEngine.caption)}"))
            setRunning(true)
        } catch (e: Exception) {
            showMonitorError(e.message ?: "開始に失敗しました")
        }
    }

    private fun renderStatus(s: AudioEngine.AudioStatus) {
        // Voice presence is the only 100ms display; no per-frame list rebuilding.
        val liveText = if (activeVoiceMode)
            if (s.inputVoiceDetected) "音声入力: 検出中" else "音声入力: 検出なし"
            else "音声入力: —"
        val localizedLiveText = UiLanguage.text(this, liveText)
        if (inputDetectionInfo.text.toString() != localizedLiveText) inputDetectionInfo.text = localizedLiveText
        // Everything else is repainted only when AudioPerfMeter publishes a new
        // five-second snapshot. Waiting/stop/error messages stay visible.
        if (shownPerfRevision != s.perfRevision) {
            shownPerfRevision = s.perfRevision
            showMonitor(s.perfSummary)
        }
        // Reset warning eligibility when an external output becomes the actual route.
        // A subsequent switch back to the internal speaker must warn again.
        if (activeOutputTarget == OutputTarget.ANDROID &&
            !s.routedToPhoneSpeaker && !s.route.contains("確認中")) {
            speakerWarningShown = false
        }
        if (activeOutputTarget == OutputTarget.ANDROID && s.routedToPhoneSpeaker &&
            !speakerWarningShown && !isFinishing) {
            speakerWarningShown = true
            AlertDialog.Builder(this)
                .setTitle(UiLanguage.text(this, "内蔵スピーカーへの出力を検出"))
                .setMessage(UiLanguage.text(this, "実際の音声出力先がスマホ内蔵スピーカーです。ハウリングする場合があります。音量を下げるか、外部出力へ切り替えてください。"))
                .setNegativeButton(UiLanguage.text(this, "停止する")) { _, _ -> stopAudio() }
                .setPositiveButton(UiLanguage.text(this, "続行する"), null)
                .show()
        }
    }

    private fun setRunning(value: Boolean) {
        active = value
        val androidConverted = value && activeVoiceMode &&
            activeOutputTarget == OutputTarget.ANDROID && !activeDirectMic && !activeMidiMode
        val androidRaw = value && activeVoiceMode &&
            activeOutputTarget == OutputTarget.ANDROID && activeDirectMic
        val pcConverted = value && activeVoiceMode &&
            activeOutputTarget == OutputTarget.PC && !activeDirectMic && !activeMidiMode
        val androidMidi = value && activeVoiceMode && activeMidiMode &&
            activeOutputTarget == OutputTarget.ANDROID
        val pcMidi = value && activeVoiceMode && activeMidiMode &&
            activeOutputTarget == OutputTarget.PC
        val pcRaw = value && activeVoiceMode &&
            activeOutputTarget == OutputTarget.PC && activeDirectMic
        startVoice.isEnabled = !value || (androidConverted && !stoppingAudio)
        startVoice.text = if (androidConverted) "■ 音程変換再生を停止"
                          else "マイク入力を音程変換して再生"
        startMidiAndroid.isEnabled = !value || (androidMidi && !stoppingAudio)
        startMidiAndroid.text = if (androidMidi) "■ MIDI音程変換再生を停止"
            else "マイク入力をMIDIを基に音程変換して再生"
        startRawAndroid.isEnabled = !value || (androidRaw && !stoppingAudio)
        startRawAndroid.text = if (androidRaw) "■ マイク入力の再生を停止"
                               else "マイク入力をそのまま再生"
        startPcVoice.isEnabled = !value || (pcConverted && !stoppingAudio)
        startPcVoice.text = if (pcConverted) "■ 音程変換送信を停止"
                            else "マイク入力を音程変換してPCへ送る"
        startMidiPc.isEnabled = !value || (pcMidi && !stoppingAudio)
        startMidiPc.text = if (pcMidi) "■ MIDI音程変換送信を停止"
            else "マイク入力をMIDIを基に音程変換してPCへ送る"
        startRawPc.isEnabled = !value || (pcRaw && !stoppingAudio)
        startRawPc.text = if (pcRaw) "■ マイク入力の送信を停止"
                          else "マイク入力をそのままPCへ送る"
        startTest.isEnabled = !value || (playingAndroidTest && !stoppingAudio)
        startTest.text = if (value && playingAndroidTest) "■ 楽譜のテスト再生を停止"
                         else "楽譜をテスト音で再生"
        startPcTest.isEnabled = !value
        pcUsbCheck.isEnabled = !value
        pcHostInput.isEnabled = !value && !pcUsbCheck.isChecked
        scoreInput.isEnabled = !value
        scoreCopyButton.isEnabled = !value
        scoreRestoreButton.isEnabled = !value
        scoreEditorButton.isEnabled = !value
        savePresetButton.isEnabled = !value
        if (::presetButtons.isInitialized) for (button in presetButtons) button.isEnabled = !value
        voiceEngineSpinner.isEnabled = !value
        languageSpinner.isEnabled = !value
        pauseScoreOnSilenceCheck.isEnabled = !value
        shortGapLegatoCheck.isEnabled = !value
        noiseGateCheck.isEnabled = !value
        cpuAffinityCheck.isEnabled = !value
        refreshAutoPitchUi()
        noiseGateThresholdSlider.isEnabled = !value
        originalMonitorCheck.isEnabled = !value &&
            !VoiceEngine.entries[voiceEngineSpinner.selectedItemPosition.coerceIn(0, VoiceEngine.entries.lastIndex)].usesPitchEngine24()
        restModeSpinner.isEnabled = !value
        if (value) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (::inputDetectionInfo.isInitialized) inputDetectionInfo.text = "音声入力: —"
            if (!isFinishing && lastAudioError == null)
                showMonitor("停止しました。再開できます。")
        }
    }

    private fun stopAudio() {
        if (!active || stoppingAudio) return
        stoppingAudio = true
        // Disable only the active stop button until AudioEngine reports completion.
        setRunning(true)
        engine.stop()
        showMonitor("停止中…")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        scoreLandscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        val editor = scoreEditor
        if (editor != null && editor.isShowing()) {
            // Keep the existing dialog, draft, undo stack and playback clock.
            editor.setLandscape(scoreLandscape)
        }
        // Keep the existing view hierarchy and dialogs. Android remeasures them in place.
        resizeParts?.invoke()
    }

    override fun onPause() {
        stopMidiPartPreview()
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        autoPitchDialog?.dismiss()
        engine.stop() // Background recording is deliberately disabled in this prototype.
        scoreEditor?.stopRecording()
    }

    override fun onDestroy() {
        autoPitchDialog?.dismiss()
        midiLibraryDialog?.dismiss()
        midiLibraryDialog = null
        engine.stop()
        scoreEditor?.stopRecording()
        super.onDestroy()
    }
}
