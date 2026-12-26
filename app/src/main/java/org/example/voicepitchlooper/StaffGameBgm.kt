package org.example.voicepitchlooper

import android.Manifest
import android.content.ContentUris
import android.content.pm.PackageManager
import android.os.Build
import android.view.Surface
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.provider.BaseColumns
import android.provider.MediaStore
import org.json.JSONObject
import java.util.Locale

/** A single unmodified media file, placed at a signed time relative to score zero. */
internal data class StaffGameBgmFile(val uri: Uri, val name: String, val folder: String,
    val volume: String, val durationMs: Long, val isVideo: Boolean = false,
    val videoWidth: Int = 0, val videoHeight: Int = 0,
    val hasAudio: Boolean = true) {
    val key: String get() = Uri.encode(volume) + "/" + Uri.encode(folder) + "/" + Uri.encode(name)
}
internal data class StaffGameBgm(val file: StaffGameBgmFile, val offsetMs: Long = 0L,
    val bgaTransparency: Int = 50, val audioKey: String? = null,
    val audioFile: StaffGameBgmFile? = null, val audioStartMs: Long = 0L) {
    val firstStartMs: Long get() = if (audioFile == null) offsetMs else minOf(offsetMs, audioStartMs)
    val durationMs: Long get() = file.durationMs
    val audioMissing: Boolean get() = audioKey != null && audioFile == null
}

internal fun staffGameBgmOffset(offset: Long, duration: Long, scoreDuration: Long): Long =
    offset.coerceIn(1L - duration.coerceAtLeast(1L), (scoreDuration - 1L).coerceAtLeast(0L))

// Keep per-output positions in the media record so cleanup remains atomic.
internal fun trainingPosition(record: JSONObject, output: String): Long {
    val fallback = record.optLong("originalOffsetMs", record.optLong("offsetMs", 0L))
    return record.optJSONObject("outputOffsets")?.optLong(output, fallback) ?: fallback
}

internal fun JSONObject.putTrainingPosition(old: JSONObject?, output: String, offset: Long) {
    val positions = old?.optJSONObject("outputOffsets") ?: JSONObject()
    val original = old?.optLong("originalOffsetMs", old.optLong("offsetMs", 0L)) ?: 0L
    put("originalOffsetMs", original)
    put("outputOffsets", positions.put(output, offset))
    put("offsetMs", offset)
}

internal class StaffGameBgmStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("utamaru_staff_game_bgm_scores_v1", Context.MODE_PRIVATE)
    fun has(file: StaffGameBgmFile) = prefs.contains(file.key)
    // A secondary track shares the main audio record, but never imports its score.
    fun position(file: StaffGameBgmFile, output: String): Long {
        val raw = prefs.getString(file.key, null) ?: return 0L
        return trainingPosition(JSONObject(raw), output)
    }
    fun trainingKey(file: StaffGameBgmFile): Int =
        prefs.getString(file.key, null)?.let { JSONObject(it).optInt("trainingKey",0).coerceIn(-12,12) } ?: 0
    fun save(bgm: StaffGameBgm, notes: List<ScoreNote>, bpm: Double, countInBeats: Int,
             missing: Set<String>, output: String, keyShift: Int): List<StaffGameBgmFile> {
        val score = ScoreParser.serialize(notes)
        val editor = prefs.edit()
        val changed = mutableListOf<StaffGameBgmFile>()
        fun write(file: StaffGameBgmFile, offset: Long, audioKey: String?, transparency: Int) {
            if (file.key in missing) return
            val old = prefs.getString(file.key, null)?.let { JSONObject(it) }
            val record = JSONObject().apply {
                putTrainingPosition(old, output, offset)
                // A video may use another song as its backing. Preserve that song's own key.
                put("trainingKey", if (file.key == bgm.file.key) keyShift else old?.optInt("trainingKey",0) ?: 0)
                audioKey?.let { put("audioKey", it) }
                put("score", score); put("bpm", bpm)
                put("countInBeats", countInBeats)
                put("bgaTransparency", transparency.coerceIn(0, 100))
            }.toString()
            if (prefs.getString(file.key, null) != record) {
                editor.putString(file.key, record)
                changed.add(file)
            }
        }
        write(bgm.file, bgm.offsetMs, bgm.audioKey, bgm.bgaTransparency)
        bgm.audioFile?.let { write(it, bgm.audioStartMs, null, 50) }
        if (changed.isNotEmpty()) check(editor.commit()) { "Training media save failed" }
        return changed
    }
    fun savedKeys(): Set<String> = prefs.all.keys.toSet()
    fun removeSaved(keys: Set<String>): Set<String> = removeSavedMediaPreferences(prefs, keys)
    fun load(file: StaffGameBgmFile, output: String): StaffGameSavedScore? {
        val raw = prefs.getString(file.key, null) ?: return null
        val value = JSONObject(raw)
        val score = value.getString("score")
        // The text parser rejects a completely silent score; the editor allows one.
        val notes = if (score.isNotEmpty() && score.all { it == ' ' })
            ScoreParser.completeMeasures(List(score.length.coerceAtMost(ScoreParser.MAX_BEATS)) { ScoreNote("休符", null) })
        else ScoreParser.parseCompleteMeasures(score)
        val bpm = normalizeScoreBpm(value.getDouble("bpm"))
        return StaffGameSavedScore(notes, bpm, trainingPosition(value, output),
            staffGameValidCount(value.optInt("countInBeats", -1)),
            value.optInt("bgaTransparency", 50).coerceIn(0, 100),
            value.optString("audioKey", "").takeIf { file.isVideo && it.isNotEmpty() })
    }
}

internal object StaffGameBgmLibrary {
    private fun granted(context: Context, permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    fun canReadAudio(context: Context) = granted(context, if (Build.VERSION.SDK_INT >= 33)
        Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE)
    fun canReadVideo(context: Context) = if (Build.VERSION.SDK_INT >= 33)
        granted(context, Manifest.permission.READ_MEDIA_VIDEO) ||
            (Build.VERSION.SDK_INT >= 34 && granted(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED))
        else canReadAudio(context)

    // Old records are keyed by path, without a media type. Absence is conclusive
    // only when both audio and all video are visible and the volume stays mounted.
    private fun hasCompleteReadAccess(context: Context): Boolean = canReadAudio(context) &&
        (Build.VERSION.SDK_INT < 33 || granted(context, Manifest.permission.READ_MEDIA_VIDEO))

    fun scanWithCoverage(context: Context): StaffGameBgmScan {
        val completeBefore = hasCompleteReadAccess(context)
        val volumesBefore = if (completeBefore) MediaStore.getExternalVolumeNames(context) else emptySet()
        val entries = scan(context)
        val completeAfter = hasCompleteReadAccess(context)
        val volumesAfter = if (completeAfter) MediaStore.getExternalVolumeNames(context) else emptySet()
        val completeVolumes = if (completeBefore && completeAfter && volumesBefore == volumesAfter)
            volumesBefore else emptySet()
        return StaffGameBgmScan(entries, completeVolumes)
    }

    fun scan(context: Context): List<StaffGameBgmFile> = scanFiles(context, false)

    fun scanStaffAudio(context: Context): List<StaffGameBgmFile> = scanFiles(context, true)

    private fun scanFiles(context: Context, staffOnly: Boolean): List<StaffGameBgmFile> {
        val cols = arrayOf(BaseColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.VOLUME_NAME,
            MediaStore.MediaColumns.DURATION, MediaStore.MediaColumns.MIME_TYPE)
        val items = mutableListOf<StaffGameBgmFile>()
        fun collect(video: Boolean) {
            val collection = if (video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
                else MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
            val args = if (video) null else if (staffOnly) arrayOf("download/%", "music/%")
                else arrayOf("download/%", "music/%", "movies/%")
            val selection = args?.joinToString(" OR ", "(", ")") {
                "LOWER(${MediaStore.MediaColumns.RELATIVE_PATH}) LIKE ?"
            }
            val cursor = context.contentResolver.query(collection, cols, selection, args, null)
                ?: error("MediaStore query failed")
            cursor.use {
                while (it.moveToNext()) {
                    val name = it.getString(1) ?: continue
                    val folder = it.getString(2)?.trimEnd('/').orEmpty()
                    val volume = it.getString(3) ?: continue
                    val mime = it.getString(5).orEmpty()
                    if (staffOnly && (!MidiLibrary.isLibraryFolder(folder) ||
                            (mime.isNotBlank() && !mime.startsWith("audio/", true)))) continue
                    val audioFolder = MidiLibrary.isLibraryFolder(folder) ||
                        folder.substringBefore('/').equals("movies", ignoreCase = true)
                    if (!video && (!audioFolder || MidiLibrary.isMidiName(name) ||
                            mime.contains("midi", true))) continue
                    val base = if (video) MediaStore.Video.Media.getContentUri(volume)
                        else MediaStore.Audio.Media.getContentUri(volume)
                    val uri = ContentUris.withAppendedId(base, it.getLong(0))
                    items.add(StaffGameBgmFile(uri, name, folder, volume, it.getLong(4), isVideo = video))
                }
            }
        }
        if (canReadAudio(context)) collect(false)
        if (!staffOnly && canReadVideo(context)) collect(true)
        return items.distinctBy { it.key }.sortedWith(compareBy<StaffGameBgmFile> { it.name.lowercase(Locale.ROOT) }
            .thenBy { it.folder.lowercase(Locale.ROOT) }.thenBy { it.volume })
    }
    // Only suppress the output warning when a readable video is confirmed to have no audio.
    // Unknown or inaccessible track metadata keeps the existing safety warning.
    private fun videoHasAudio(context: Context, uri: Uri): Boolean {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            var foundVideo = false
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
                    ?: return true
                if (mime.startsWith("audio/", ignoreCase = true)) return true
                if (mime.startsWith("video/", ignoreCase = true)) foundVideo = true
            }
            !foundVideo
        } catch (_: Exception) {
            true
        } finally {
            extractor.release()
        }
    }
    fun resolve(context: Context, file: StaffGameBgmFile): StaffGameBgmFile {
        if (!file.isVideo && file.durationMs > 0) return file
        val resolved = if (file.isVideo) file.copy(hasAudio = videoHasAudio(context, file.uri)) else file
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, file.uri)
            val ms = file.durationMs.takeIf { it > 0 } ?:
                (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L)
            check(ms > 0) { "Invalid media duration" }
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val swap = rotation % 180 != 0
            return resolved.copy(durationMs = ms, videoWidth = if (swap) height else width,
                videoHeight = if (swap) width else height)
        } catch (e: Exception) {
            // Metadata can fail on a device that still supports audio playback.
            if (file.isVideo && file.durationMs > 0) return resolved
            throw e
        } finally { retriever.release() }
    }
    fun hasExternalOutput(context: Context): Boolean {
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val external = setOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_ACCESSORY, AudioDeviceInfo.TYPE_HDMI,
            AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC,
            AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL,
            AudioDeviceInfo.TYPE_AUX_LINE, AudioDeviceInfo.TYPE_HEARING_AID, AudioDeviceInfo.TYPE_DOCK)
        return manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in external }
    }
}

// A single owner hands the prepared player from the view to the capture worker.
// Serialize disposal with preparation so switching tracks never blocks the UI.
internal class StaffVideoPreparation(context: Context, val uri: Uri, surface: Surface) {
    private companion object {
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "utamaru-video-prepare")
        }
    }
    @Volatile private var discarded = false
    private val result = worker.submit<MediaPlayer?> {
        var player: MediaPlayer? = null
        try {
            if (discarded || !surface.isValid) return@submit null
            val p = MediaPlayer()
            player = p
            p.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            p.setSurface(surface)
            p.setDataSource(context, uri)
            p.prepare()
            if (discarded || !surface.isValid) return@submit null
            player = null
            p
        } catch (_: Exception) {
            null // Retry through normal playback setup.
        } finally {
            player?.release()
            surface.release()
        }
    }
    @Synchronized fun take(): MediaPlayer? {
        if (discarded) return null
        val ready = result.get()
        discarded = true
        return ready
    }
    @Synchronized fun discard() {
        if (discarded) return
        discarded = true
        worker.execute { runCatching { result.get()?.release() } }
    }
}

/** Finish setup before microphone/clock initialization. */
internal class StaffGameBgmPlayback(context: Context, private val bgm: StaffGameBgm,
    surface: Surface? = null, onVideoFrame: (Boolean) -> Unit = {},
    onVideoSize: (Int, Int) -> Unit = { _, _ -> }, onVideoFallback: () -> Unit = {},
    private val preparedVideo: StaffVideoPreparation? = null) : AutoCloseable {
    @Volatile private var activePlayer: MediaPlayer? = null
    @Volatile private var failure: String? = null
    @Volatile private var replacement: MediaPlayer? = null
    private var nextSync = 0.0
    private var driftChecks = 0
    private var videoStarted = false
    private var audioStarted = false
    private fun prepare(context: Context, surface: Surface?, onVideoFrame: (Boolean) -> Unit,
        onVideoSize: (Int, Int) -> Unit, source: StaffGameBgmFile = bgm.file): MediaPlayer {
        val ready = if (surface != null) preparedVideo?.take() else null
        val p = ready ?: MediaPlayer()
        try {
            if (ready == null) p.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            p.setOnErrorListener { _, what, extra ->
                if (activePlayer === p || replacement === p) failure = "BGM: $what / $extra"
                true
            }
            if (surface != null) {
                if (ready == null) p.setSurface(surface)
                p.setOnInfoListener { _, what, _ ->
                    if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START && activePlayer === p) onVideoFrame(true)
                    false
                }
                p.setOnVideoSizeChangedListener { _, width, height ->
                    if (activePlayer === p) onVideoSize(width, height)
                }
                p.setOnCompletionListener { if (activePlayer === p) onVideoFrame(false) }
            }
            if (ready == null) {
                p.setDataSource(context, source.uri)
                p.prepare()
            } else {
                check(p.duration >= 0)
            }
            if (source.isVideo && bgm.audioFile != null) p.setVolume(0f, 0f)
            return p
        } catch (e: Exception) { p.release(); throw e }
    }
    init {
        check(!bgm.audioMissing) { context.getString(R.string.training_audio_missing) }
        val audio = bgm.audioFile
        try {
            // A replacement never falls back to the original soundtrack, including
            // when transparency is 100% or no video surface could be obtained.
            if (audio != null) replacement = prepare(context, null, onVideoFrame, onVideoSize, audio)
            if (surface != null) {
                activePlayer = try {
                    try { prepare(context, surface, onVideoFrame, onVideoSize) }
                    catch (e: Exception) {
                        if (preparedVideo == null) throw e
                        prepare(context, surface, onVideoFrame, onVideoSize)
                    }
                }
                catch (_: Exception) {
                    onVideoFallback()
                    null
                }
                activePlayer?.let { p ->
                    if (p.videoWidth > 0 && p.videoHeight > 0) onVideoSize(p.videoWidth, p.videoHeight)
                }
            }
            if (activePlayer == null && audio == null)
                activePlayer = prepare(context, null, onVideoFrame, onVideoSize)
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    /** Each track starts at its own signed position on the score timeline.
     * Correct only sustained video drift. Never seek the audible backing track. */
    fun advance(scoreSeconds: Double) {
        failure?.let { error(it) }
        if (!audioStarted && replacement != null && scoreSeconds >= bgm.audioStartMs / 1000.0) {
            replacement?.start()
            audioStarted = true
            nextSync = scoreSeconds + 0.75
        }
        if (!videoStarted && scoreSeconds >= bgm.offsetMs / 1000.0) {
            activePlayer?.start()
            videoStarted = true
            nextSync = scoreSeconds + 0.75
        }
        if (!videoStarted || !audioStarted || scoreSeconds < nextSync) return
        val audio = replacement ?: return
        val video = activePlayer ?: return
        nextSync = scoreSeconds + 0.5
        if (!audio.isPlaying || !video.isPlaying) return
        val target = audio.currentPosition.toLong() + bgm.audioStartMs - bgm.offsetMs
        val drift = kotlin.math.abs(video.currentPosition.toLong() - target)
        driftChecks = if (drift > 100L) driftChecks + 1 else 0
        if (driftChecks >= 2 && target in 0L until bgm.file.durationMs) {
            video.seekTo(target, MediaPlayer.SEEK_CLOSEST)
            driftChecks = 0
            nextSync = scoreSeconds + 1.5
        }
    }
    override fun close() {
        val p = activePlayer
        val audio = replacement
        activePlayer = null
        replacement = null
        try { audio?.release() } catch (_: Exception) {}
        try { p?.release() } catch (_: Exception) {}
    }
}
