package org.example.voicepitchlooper

import android.content.Context
import android.net.Uri
import java.io.File

/** A single disposable WAV per editor. Only the playback copy sees its URI. */
internal class TrainingKeyCache {
    private var cached: File? = null
    private var source: StaffGameBgmFile? = null
    private var semitones = 0
    fun clear() {
        cached?.delete()
        cached = null
        source = null
    }
    fun find(file: StaffGameBgmFile, key: Int): File? =
        cached?.takeIf { source == file && semitones == key && it.length()>44 }
    fun put(file: StaffGameBgmFile, key: Int, result: File) {
        clear()
        cached = result
        source = file
        semitones = key
    }
    companion object {
        fun build(ctx: Context, source: StaffGameBgmFile, key: Int, progress: (Int) -> Unit): File {
            val clip = EditorMediaDecoder.decode(ctx, source) { progress(-1) }
            try {
                progress(0)
                check(ctx.cacheDir.usableSpace > clip.frames*2 + 8388608L) { "Not enough free storage" }
                val file = File.createTempFile("training_key_", ".wav", ctx.cacheDir)
                try {
                    TrainingTranspose.convert(clip.pcm, file, key, progress)
                    check(file.length() == 44L + clip.frames*2)
                    return file
                } catch (e: Throwable) {
                    file.delete()
                    throw e
                }
            } finally { clip.pcm.delete() }
        }
        fun playback(bgm: StaffGameBgm, file: File): StaffGameBgm {
            val source = bgm.audioFile ?: bgm.file
            val audio = source.copy(uri=Uri.fromFile(file), isVideo=false, hasAudio=true,
                videoWidth=0, videoHeight=0, name=file.name)
            return if (bgm.file.isVideo) bgm.copy(audioFile=audio,
                audioStartMs=if (bgm.audioFile == null) bgm.offsetMs else bgm.audioStartMs)
            else bgm.copy(file=audio)
        }
    }
}
