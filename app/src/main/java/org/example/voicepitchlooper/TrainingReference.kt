package org.example.voicepitchlooper
import android.content.Context
import android.media.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

internal object TrainingReference {
    private const val RATE = 48000
    fun stream(context: Context, file: StaffGameBgmFile, target: TrainingEcho) {
        fun check() { check(!target.stopped) }
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, file.uri, null)
            val audio = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("No audio track")
            val format = extractor.getTrackFormat(audio)
            val mime = checkNotNull(format.getString(MediaFormat.KEY_MIME))
            extractor.selectTrack(audio)
            var frames = 0L
            fun write(value: Double) { target.put(value); frames++ }
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
            var inputIndex = 0L
            var segmentStart = 0L
            var outputIndex = 0L
            var last = 0.0
            var haveLast = false
            fun finishSegment() {
                val end = (inputIndex * RATE.toDouble()/sampleRate).roundToLong()
                while (haveLast && outputIndex < end) { write(last); outputIndex++ }
            }
            fun setFormat(f: MediaFormat) {
                val sr = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                val ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                val enc = if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                if (sr != sampleRate || ch != channels || enc != encoding) {
                    finishSegment(); sampleRate=sr; channels=ch; encoding=enc
                    segmentStart=frames; inputIndex=0; outputIndex=0; haveLast=false
                }
            }
            fun consume(buffer: ByteBuffer, ptsUs: Long) {
                check(sampleRate > 0 && channels in 1..32) { "Invalid PCM format" }
                val bytes = when(encoding) {
                    AudioFormat.ENCODING_PCM_8BIT -> 1
                    AudioFormat.ENCODING_PCM_16BIT -> 2
                    AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
                    AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                    else -> error("Unsupported PCM encoding: $encoding")
                }
                buffer.order(ByteOrder.LITTLE_ENDIAN)
                val expected = segmentStart + (inputIndex * RATE.toDouble()/sampleRate).roundToLong()
                val timestamp = (ptsUs * RATE / 1_000_000L).coerceAtLeast(0L)
                // Honour a leading delay or a genuine gap in container timestamps.
                if ((!haveLast && timestamp > expected) || timestamp - expected > RATE/10) {
                    finishSegment(); while(frames < timestamp) write(0.0)
                    segmentStart=frames; inputIndex=0; outputIndex=0; haveLast=false
                }
                while(buffer.remaining() >= bytes*channels) {
                    var v = 0.0
                    repeat(channels) {
                        v += when(encoding) {
                            AudioFormat.ENCODING_PCM_8BIT -> ((buffer.get().toInt() and 255)-128)/128.0
                            AudioFormat.ENCODING_PCM_16BIT -> buffer.short/32768.0
                            AudioFormat.ENCODING_PCM_FLOAT -> buffer.float.toDouble().let { if(it.isFinite())it else 0.0 }
                            AudioFormat.ENCODING_PCM_32BIT -> buffer.int/2147483648.0
                            else -> ((buffer.get().toInt() and 255) or ((buffer.get().toInt() and 255) shl 8) or (buffer.get().toInt() shl 16))/8388608.0
                        }
                    }
                    v /= channels
                    if (!haveLast) { last=v; haveLast=true }
                    // Linear interpolation on a continuous sample clock, independent of codec buffer boundaries.
                    while(outputIndex * sampleRate <= inputIndex * RATE) {
                        val fraction = (outputIndex*sampleRate - (inputIndex-1)*RATE).toDouble()/RATE
                        write(last+(v-last)*fraction.coerceIn(0.0,1.0)); outputIndex++
                    }
                    last=v; inputIndex++
                }
            }
            if(mime == "audio/raw") {
                val raw=ByteBuffer.allocateDirect(1024*1024)
                while(true) {
                    check(); raw.clear(); val n=extractor.readSampleData(raw,0)
                    if(n<0)break
                    raw.position(0);raw.limit(n);consume(raw,extractor.sampleTime);extractor.advance()
                }
            } else {
                val decoder=MediaCodec.createDecoderByType(mime); codec=decoder
                decoder.configure(format,null,null,0);decoder.start()
                val info=MediaCodec.BufferInfo();var sent=false;var done=false
                var idle=0
                while(!done) {
                    check(); var worked=false
                    if(!sent) {
                        val index=decoder.dequeueInputBuffer(5000)
                        if(index>=0) {
                            val buf=checkNotNull(decoder.getInputBuffer(index));buf.clear()
                            val n=extractor.readSampleData(buf,0)
                            if(n<0) { decoder.queueInputBuffer(index,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM);sent=true }
                            else { decoder.queueInputBuffer(index,0,n,extractor.sampleTime,0);extractor.advance() }
                            worked=true
                        }
                    }
                    val index=decoder.dequeueOutputBuffer(info,5000)
                    if(index==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { setFormat(decoder.outputFormat);worked=true }
                    else if(index>=0) {
                        try {
                            if(info.size>0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG==0) {
                                val buf=checkNotNull(decoder.getOutputBuffer(index));buf.position(info.offset);buf.limit(info.offset+info.size)
                                consume(buf,info.presentationTimeUs)
                            }
                            done=info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0
                        } finally { decoder.releaseOutputBuffer(index,false) }
                        worked=true
                    }
                    idle=if(worked)0 else idle+1;check(idle<2000) { "Audio decoder stalled" }
                }
            }
            finishSegment()
            check(frames > 0)
            target.finish()
        } finally {
            try { codec?.release() } finally { extractor.release() }
        }
    }
}
