package org.example.voicepitchlooper

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Only score-time microphone PCM is queued. Never block the microphone on storage. */
internal class TrainingRecording(context: Context, private val done: (String?) -> Unit) {
    private val resolver = context.applicationContext.contentResolver
    private val name = "UtaMaru_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS",
        java.util.Locale.ROOT).format(java.util.Date())
    private var started = false
    private val frames = ArrayBlockingQueue<ShortArray>(1024)
    @Volatile private var finished = false
    @Volatile private var overflow = false

    // Single producer. Stopping before slot zero creates no file.
    fun append(samples: ShortArray, offset: Int, count: Int) {
        if (finished || count == 0) return
        if (!frames.offer(samples.copyOfRange(offset, offset + count))) {
            overflow = true
            finished = true
        } else if (!started) {
            started = true
            try { start() } catch (e: Exception) {
                finish()
                done(null)
            }
        }
    }
    fun finish() { finished = true }

    private fun start() {
        Thread({
            val created = mutableListOf<Uri>()
            fun create(ext: String, type: String): ParcelFileDescriptor.AutoCloseOutputStream {
                val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.$ext")
                        put(MediaStore.MediaColumns.MIME_TYPE, type)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/UtaMaru/")
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }))
                created.add(uri)
                return ParcelFileDescriptor.AutoCloseOutputStream(checkNotNull(resolver.openFileDescriptor(uri, "rw")))
            }
            val result = try {
                create("wav", "audio/wav").use { wav ->
                    val output = TrainingWavWriter(wav)
                    while (!finished || frames.isNotEmpty()) {
                        val frame = frames.poll(50, TimeUnit.MILLISECONDS) ?: continue
                        output.write(frame)
                    }
                    check(!overflow)
                    output.complete()
                }
                for (uri in created) check(resolver.update(uri, ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }, null, null) == 1)
                name
            } catch (e: Exception) {
                android.util.Log.e("TrainingRecording", "Recording failed", e)
                for (uri in created) runCatching { resolver.delete(uri, null, null) }
                null
            }
            finish()
            done(result)
        }, "utamaru-training-save").start()
    }
}

internal class TrainingWavWriter(private val wav: FileOutputStream) {
    private val buffer = ByteBuffer.allocate(1920).order(ByteOrder.LITTLE_ENDIAN)
    private val data = wav.buffered(65536)
    private var bytes = 0L
    init { data.write(ByteArray(44)) }

    fun write(samples: ShortArray) {
        val size = samples.size * 2
        check(bytes + size + 36 <= 0xffffffffL)
        buffer.asShortBuffer().put(samples)
        data.write(buffer.array(), 0, size)
        bytes += size
    }
    fun complete() {
        check(bytes > 0)
        data.flush()
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt((bytes + 36).toInt()).put("WAVEfmt ".toByteArray())
        header.putInt(16).putShort(1).putShort(1).putInt(48000).putInt(96000).putShort(2).putShort(16)
        header.put("data".toByteArray()).putInt(bytes.toInt())
        wav.channel.position(0)
        wav.write(header.array())
    }
}
