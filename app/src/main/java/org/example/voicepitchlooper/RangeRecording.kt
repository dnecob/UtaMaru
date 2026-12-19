package org.example.voicepitchlooper

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.FileOutputStream
import java.io.Writer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** One queue entry per detector update. Never block the microphone on storage. */
internal class RangeRecording(context: Context, private val threshold: Int) {
    private val resolver = context.applicationContext.contentResolver
    private val name = "UtaMaru_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS",
        java.util.Locale.ROOT).format(java.util.Date())
    private class Frame(val samples: ShortArray, val hz: Double?)
    private val frames = ArrayBlockingQueue<Frame>(256)
    @Volatile private var finished = false
    @Volatile private var overflow = false

    @Synchronized fun append(samples: ShortArray, hz: Double?) {
        if (!finished && !frames.offer(Frame(samples.copyOf(), hz))) {
            overflow = true
            finished = true
        }
    }
    @Synchronized fun finish() { finished = true }

    fun start(done: (String?) -> Unit) {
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
                    create("csv", "text/csv").bufferedWriter().use { csv ->
                        val output = RangePcmWriter(wav, csv, threshold)
                        while (!finished || frames.isNotEmpty()) {
                            val frame = frames.poll(50, TimeUnit.MILLISECONDS) ?: continue
                            output.write(frame.samples, frame.hz)
                        }
                        check(!overflow)
                        output.complete()
                    }
                }
                for (uri in created) check(resolver.update(uri, ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }, null, null) == 1)
                name
            } catch (e: Exception) {
                android.util.Log.e("RangeRecording", "Recording failed", e)
                for (uri in created) runCatching { resolver.delete(uri, null, null) }
                null
            }
            finish()
            done(result)
        }, "utamaru-range-save").start()
    }
}

internal class RangePcmWriter(private val wav: FileOutputStream, private val csv: Writer,
                              private val threshold: Int) {
    private val buffer = ByteBuffer.allocate(3840).order(ByteOrder.LITTLE_ENDIAN)
    private val data = wav.buffered(65536)
    private var bytes = 0L
    init {
        data.write(ByteArray(44))
        csv.write("end_sample,end_ms,hz,threshold_percent\n")
    }
    fun write(samples: ShortArray, hz: Double?) {
        require(samples.size == 1920)
        check(bytes + 3840 + 36 <= 0xffffffffL)
        buffer.clear()
        buffer.asShortBuffer().put(samples)
        data.write(buffer.array())
        bytes += 3840
        csv.write("${bytes / 2},${bytes / 96},${hz ?: ""},$threshold\n")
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
