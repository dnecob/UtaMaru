package org.example.voicepitchlooper

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import java.io.*
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import org.json.JSONObject

internal typealias SettingsImage = Map<String, Map<String, Any>>

internal object SettingsFile {
    const val AUDIO = "utamaru_audio_settings"
    const val EDIT = "utamaru_editor_settings"
    const val STAFF = "utamaru_editor_media_scores_v1"
    const val GAME = "utamaru_staff_game_bgm_scores_v1"
    const val SLOTS = "utamaru_presets_v1"
    const val MIDI = "midi_file_settings:"
    val stores = listOf(AUDIO, EDIT, STAFF, GAME, SLOTS, "utamaru_ui_theme", "utamaru_ui_language")
    private const val MAGIC = "UtaMaru.Settings.1"
    private const val MAX = 32 * 1024 * 1024
    // Only app settings are portable. Never import permissions or arbitrary preference names.
    private val audio = mapOf(
        's' to "pc_host cpu_affinity_mode rest_playback_mode voice_engine midi_uri",
        'b' to "pause_score_on_silence pc_use_usb short_gap_legato_enabled auto_pitch_range midi_velocity_volume midi_preview_velocity midi_file_settings_migrated_v1 gate_enabled original_monitor",
        'f' to "pitch_range_min_v2 pitch_range_max_v2 auto_pitch_reference_hz",
        'i' to "noise_gate_threshold_percent score_high_pass_percent output_boost_db midi_chord_presence_db"
    ).flatMap { (type, names) -> names.split(" ").map { it to type } }.toMap()
    fun kind(store: String, key: String): Char? = when (store) {
        AUDIO -> if (key.startsWith(MIDI)) 's' else audio[key]
        EDIT -> when (key) {
            "game_bar_fraction" -> 'f'
            "game_echo_cancel", "auto_advance_notes" -> 'b'
            "game_grid_slots", "game_count_in_beats", "game_pitch_tolerance_percent",
            "game_noise_threshold_percent", "media_score_rms_milli" -> 'i'
            else -> null
        }
        SLOTS -> when {
            key == "last_slot" || key.matches(Regex("(bpm|format)_[012]")) -> 'i'
            key.matches(Regex("(score|name|bpm_decimal)_[012]")) -> 's'
            else -> null
        }
        STAFF, GAME -> 's'
        "utamaru_ui_theme" -> if (key == "mode") 's' else null
        "utamaru_ui_language" -> if (key == "language") 's' else null
        else -> null
    }

    private class Budget {
        var bytes = MAX
        var entries = 50000
        fun charge(n: Int): Int {
            require(n in 0..bytes)
            bytes -= n
            return n
        }
        fun count(n: Int): Int {
            require(n in 0..entries)
            entries -= n
            return n
        }
    }
    fun write(stream: OutputStream, image: SettingsImage) {
        val budget = Budget()
        DataOutputStream(GZIPOutputStream(stream.buffered())).use { out ->
            fun string(s: String) {
                val bytes = s.toByteArray()
                out.writeInt(budget.charge(bytes.size))
                out.write(bytes)
            }
            out.writeUTF(MAGIC)
            for (store in stores) {
                val values = image.getValue(store)
                out.writeUTF(store)
                out.writeInt(budget.count(values.size))
                for ((key, value) in values) {
                    string(key)
                    when (kind(store, key)) {
                        's' -> string(value as String)
                        'b' -> out.writeBoolean(value as Boolean)
                        'i' -> out.writeInt(value as Int)
                        'f' -> out.writeFloat(value as Float)
                        else -> error("Unknown preference")
                    }
                }
            }
        }
    }
    fun read(stream: InputStream): SettingsImage {
        val budget = Budget()
        return DataInputStream(GZIPInputStream(stream.buffered()).buffered()).use { input ->
            fun string(): String {
                val bytes = ByteArray(budget.charge(input.readInt()))
                input.readFully(bytes)
                return bytes.decodeToString(throwOnInvalidSequence = true).also { require('\u0000' !in it) }
            }
            require(input.readUTF() == MAGIC)
            val image = stores.associateWith { store ->
                require(input.readUTF() == store)
                val values = mutableMapOf<String, Any>()
                repeat(budget.count(input.readInt())) {
                    val k = string()
                    require(k !in values)
                    values[k] = when (kind(store, k)) {
                        's' -> string()
                        'b' -> input.readUnsignedByte().also { require(it <= 1) } == 1
                        'i' -> input.readInt()
                        'f' -> input.readFloat().also { require(it.isFinite()) }
                        else -> error("Unknown preference")
                    }
                }
                values
            }
            require(input.read() == -1) // also check gzip trailer
            image
        }
    }

    fun merge(old: SettingsImage, incoming: SettingsImage): SettingsImage = stores.associateWith { store ->
        val before = old.getValue(store)
        val next = incoming.getValue(store)
        when (store) {
            AUDIO -> before.filterKeys { it.startsWith(MIDI) } + next
            STAFF -> before + next
            GAME -> before + next.mapValues { (key, raw) ->
                val local = before[key] as? String
                val obj = JSONObject(raw as String)
                val offsets = local?.let { JSONObject(it).optJSONObject("outputOffsets") }
                if (offsets == null) raw else {
                    val imported = obj.optJSONObject("outputOffsets")
                    imported?.keys()?.forEach { k -> offsets.put(k, imported.get(k)) }
                    obj.put("outputOffsets", offsets).toString()
                }
            }
            SLOTS -> before.filterKeys { key ->
                key == "last_slot" || "score_" + key.substringAfterLast('_') !in next
            } + next
            else -> next
        }
    }
}

private object SettingsStorage {
    fun snapshot(c: Context): SettingsImage = SettingsFile.stores.associateWith { store ->
        c.getSharedPreferences(store, 0).all.filterKeys { SettingsFile.kind(store, it) != null }
            .mapValues { requireNotNull(it.value) }
    }
    private fun applyImage(c: Context, image: SettingsImage) {
        var ok = true
        for ((store, values) in image) {
            val prefs = c.getSharedPreferences(store, 0)
            val edit = prefs.edit()
            prefs.all.keys.filter { SettingsFile.kind(store, it) != null && it !in values }.forEach { edit.remove(it) }
            for ((key, v) in values) when (v) {
                is String -> edit.putString(key, v)
                is Boolean -> edit.putBoolean(key, v)
                is Int -> edit.putInt(key, v)
                is Float -> edit.putFloat(key, v)
                else -> error("Unknown type")
            }
            if (!edit.commit()) ok = false
        }
        check(ok)
    }
    private fun pending(c: Context) = File(c.noBackupFilesDir, "settings-restore.pending")
    @Synchronized fun recover(c: Context) {
        val file = pending(c)
        if (file.exists()) {
            applyImage(c, file.inputStream().use { SettingsFile.read(it) })
            check(file.delete())
        }
    }
    @Synchronized fun restore(c: Context, data: SettingsImage) {
        recover(c)
        val old = snapshot(c)
        val merged = SettingsFile.merge(old, data)
        val tmp = File(c.noBackupFilesDir, "settings-restore.tmp")
        try {
            tmp.outputStream().use { SettingsFile.write(it, old) }
            tmp.inputStream().use { check(SettingsFile.read(it) == old) }
            check(tmp.renameTo(pending(c)))
            try {
                applyImage(c, merged)
                check(pending(c).delete())
            } catch (e: Exception) {
                recover(c)
                throw e
            }
        } finally { tmp.delete() }
    }
}

internal class SettingsBackup(private val a: Activity, private val busy: () -> Boolean,
                              private val current: () -> Map<String, Any>) {
    companion object {
        private const val SAVE = 620
        private const val LOAD = 621
        fun recover(c: Context) = runCatching { SettingsStorage.recover(c) }.isSuccess
    }
    private fun tr(ja: String, en: String, zh: String) = when(a.resources.configuration.locales[0].language) {
        "ja" -> ja
        "zh" -> zh
        else -> en
    }
    val title = tr("設定のバックアップと復元", "Backup and restore", "備份與還原設定")
    val save = tr("バックアップ", "Back up", "備份")
    val load = tr("復元", "Restore", "還原")
    val note = tr("保存済みの設定・楽譜をまとめて保存します。編集中の楽譜は先にプリセットに保存してください。音声・動画・MIDIファイルは含みません。",
        "Includes saved settings and scores. Save edits to a preset first. Audio, video and MIDI files are excluded.",
        "備份已儲存的設定與樂譜。請先將編輯中的樂譜存入預設。音訊、影片與 MIDI 檔案不包含在內。")
    private fun toast(msg: String) = Toast.makeText(a, msg, Toast.LENGTH_LONG).show()
    private fun stopped(): Boolean {
        if (!busy()) return true
        toast(tr("再生を停止してください。", "Stop playback first.", "請先停止播放。"))
        return false
    }
    fun pick(export: Boolean) {
        if (!stopped()) return
        val intent = Intent(if (export) Intent.ACTION_CREATE_DOCUMENT else Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(if (export) "application/octet-stream" else "*/*")
        if (export) {
            val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
            intent.putExtra(Intent.EXTRA_TITLE, "UtaMaru_$stamp.utamaru")
        }
        try { a.startActivityForResult(intent, if (export) SAVE else LOAD) }
        catch (_: Exception) { toast(tr("ファイル選択画面を開けません。","Cannot open file picker.","無法開啟檔案選擇器。")) }
    }
    private fun AlertDialog.Builder.showFitted(): AlertDialog {
        val dialog = create()
        val host = a.window.decorView
        fun fit() {
            if (!dialog.isShowing) return
            val metrics = host.resources.displayMetrics
            val available = host.width.takeIf { it > 0 } ?: metrics.widthPixels
            val width = minOf(available * 94 / 100, (560 * metrics.density).toInt()).coerceAtLeast(1)
            dialog.window?.apply {
                setGravity(Gravity.CENTER)
                setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
        val resize = View.OnLayoutChangeListener { _, l, _, r, _, oldL, _, oldR, _ ->
            if (r - l != oldR - oldL) fit()
        }
        dialog.setOnDismissListener { host.removeOnLayoutChangeListener(resize) }
        dialog.show()
        host.addOnLayoutChangeListener(resize)
        fit()
        host.post { fit() }
        return dialog
    }

    private fun <T> work(failure: String, task: () -> T, done: (T) -> Unit) {
        val dialog = AlertDialog.Builder(a).setTitle(title)
            .setMessage(tr("処理中…", "Working…", "處理中…")).setCancelable(false).showFitted()
        Thread {
            val result = runCatching(task)
            a.runOnUiThread {
                if (!a.isDestroyed && !a.isFinishing) {
                    dialog.dismiss()
                    result.fold(done) { toast(failure) }
                }
            }
        }.start()
    }
    fun result(code: Int, status: Int, uri: Uri?): Boolean {
        if (code != SAVE && code != LOAD) return false
        if (status != Activity.RESULT_OK || uri == null || !stopped()) return true
        val resolver = a.contentResolver
        if (code == SAVE) {
            val overrides = current()
            work(tr("バックアップに失敗しました。","Backup failed.","備份失敗。"), {
                val image = SettingsStorage.snapshot(a).toMutableMap()
                image[SettingsFile.AUDIO] = image.getValue(SettingsFile.AUDIO) + overrides
                requireNotNull(resolver.openOutputStream(uri, "wt")).use { SettingsFile.write(it, image) }
            }) { toast(tr("バックアップを保存しました。","Backup saved.","已儲存備份。")) }
        } else {
            work(tr("唄まるのバックアップを読み込めません。ファイルを確認してください。","Cannot read UtaMaru backup.","無法讀取備份。"), {
                requireNotNull(resolver.openInputStream(uri)).use { SettingsFile.read(it) }
            }) { confirm(it) }
        }
        return true
    }
    private fun confirm(image: SettingsImage) {
        val warning = tr("共通設定と、同じ曲・同じプリセット枠のデータを上書きします。端末にだけある曲や保存枠は残ります。未保存の編集内容は失われます。復元しますか？",
            "Replace general settings, matching songs and preset slots? Local-only songs and slots are kept. Unsaved edits will be lost.",
            "還原將覆寫一般設定、相同歌曲與相同預設欄位。保留僅在本機的歌曲和欄位。未儲存的編輯將遺失。要還原嗎？")
        AlertDialog.Builder(a).setTitle(load).setMessage(warning).setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(load) { _, _ ->
                if (stopped()) work(tr("復元に失敗しました。","Restore failed.","還原失敗。"), {
                    SettingsStorage.restore(a, image)
                }) {
                    toast(tr("設定を復元しました。","Settings restored.","已還原設定。"))
                    a.startActivity(Intent(a, MainActivity::class.java))
                    a.finish()
                }
            }.showFitted()
    }
}
