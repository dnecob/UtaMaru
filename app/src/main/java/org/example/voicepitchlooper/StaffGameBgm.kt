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
    val bgaTransparency: Int = 50)

internal fun staffGameBgmOffset(offset: Long, duration: Long, scoreDuration: Long): Long =
    offset.coerceIn(1L - duration.coerceAtLeast(1L), (scoreDuration - 1L).coerceAtLeast(0L))

internal class StaffGameBgmStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("utamaru_staff_game_bgm_scores_v1", Context.MODE_PRIVATE)
    fun has(file: StaffGameBgmFile) = prefs.contains(file.key)
    fun save(bgm: StaffGameBgm, notes: List<ScoreNote>, bpm: Double, countInBeats: Int) {
        prefs.edit().putString(bgm.file.key, JSONObject().apply {
            put("score", ScoreParser.serialize(notes)); put("bpm", bpm); put("offsetMs", bgm.offsetMs)
            put("countInBeats", countInBeats)
            put("bgaTransparency", bgm.bgaTransparency.coerceIn(0, 100))
        }.toString()).apply()
    }
    fun load(file: StaffGameBgmFile): StaffGameSavedScore? {
        val raw = prefs.getString(file.key, null) ?: return null
        val value = JSONObject(raw)
        val score = value.getString("score")
        // The text parser rejects a completely silent score; the editor allows one.
        val notes = if (score.isNotEmpty() && score.all { it == ' ' })
            ScoreParser.completeMeasures(List(score.length.coerceAtMost(ScoreParser.MAX_BEATS)) { ScoreNote("休符", null) })
        else ScoreParser.parseCompleteMeasures(score)
        val bpm = normalizeScoreBpm(value.getDouble("bpm"))
        return StaffGameSavedScore(notes, bpm, value.getLong("offsetMs"),
            staffGameValidCount(value.optInt("countInBeats", -1)),
            value.optInt("bgaTransparency", 50).coerceIn(0, 100))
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

    fun scan(context: Context): List<StaffGameBgmFile> {
        val cols = arrayOf(BaseColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.VOLUME_NAME,
            MediaStore.MediaColumns.DURATION, MediaStore.MediaColumns.MIME_TYPE)
        val items = mutableListOf<StaffGameBgmFile>()
        fun collect(video: Boolean) {
            val collection = if (video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
                else MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
            // Keep all indexed videos; extend the audio library to Movies as well.
            val selection = if (video) null else "(LOWER(${MediaStore.MediaColumns.RELATIVE_PATH}) LIKE ? OR " +
                "LOWER(${MediaStore.MediaColumns.RELATIVE_PATH}) LIKE ? OR " +
                "LOWER(${MediaStore.MediaColumns.RELATIVE_PATH}) LIKE ?)"
            val args = if (video) null else arrayOf("download/%", "music/%", "movies/%")
            val cursor = context.contentResolver.query(collection, cols, selection, args, null)
                ?: error("MediaStore query failed")
            cursor.use {
                while (it.moveToNext()) {
                    val name = it.getString(1) ?: continue
                    val folder = it.getString(2)?.trimEnd('/').orEmpty()
                    val volume = it.getString(3) ?: continue
                    val mime = it.getString(5).orEmpty()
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
        if (canReadVideo(context)) collect(true)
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

/** Prepared on the capture worker BEFORE microphone/clock initialization. No decoding on the UI. */
internal class StaffGameBgmPlayback(context: Context, private val bgm: StaffGameBgm,
    surface: Surface? = null, onVideoFrame: (Boolean) -> Unit = {},
    onVideoSize: (Int, Int) -> Unit = { _, _ -> }, onVideoFallback: () -> Unit = {}) : AutoCloseable {
    @Volatile private var activePlayer: MediaPlayer? = null
    @Volatile private var failure: String? = null
    private var started = false
    private fun prepare(context: Context, surface: Surface?, onVideoFrame: (Boolean) -> Unit,
        onVideoSize: (Int, Int) -> Unit): MediaPlayer {
        val p = MediaPlayer()
        try {
            p.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            p.setOnErrorListener { _, what, extra ->
                if (activePlayer === p) failure = "BGM: $what / $extra"
                true
            }
            if (surface != null) {
                p.setSurface(surface)
                p.setOnInfoListener { _, what, _ ->
                    if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START && activePlayer === p) onVideoFrame(true)
                    false
                }
                p.setOnVideoSizeChangedListener { _, width, height ->
                    if (activePlayer === p) onVideoSize(width, height)
                }
                p.setOnCompletionListener { if (activePlayer === p) onVideoFrame(false) }
            }
            p.setDataSource(context, bgm.file.uri)
            p.prepare()
            return p
        } catch (e: Exception) { p.release(); throw e }
    }
    init {
        activePlayer = if (surface != null) {
            try { prepare(context, surface, onVideoFrame, onVideoSize) }
            catch (_: Exception) {
                onVideoFallback()
                prepare(context, null, onVideoFrame, onVideoSize)
            }
        } else prepare(context, null, onVideoFrame, onVideoSize)
        if (surface != null) activePlayer?.let { p ->
            if (p.videoWidth > 0 && p.videoHeight > 0) onVideoSize(p.videoWidth, p.videoHeight)
        }
    }
    /** Signed score-relative time: start from the file head even before slot zero. */
    fun advance(scoreSeconds: Double) {
        failure?.let { error(it) }
        if (!started && scoreSeconds >= bgm.offsetMs / 1000.0) {
            checkNotNull(activePlayer).start()
            started = true
        }
    }
    override fun close() {
        val p = activePlayer
        activePlayer = null
        try { p?.release() } catch (_: Exception) {}
    }
}
