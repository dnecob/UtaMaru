package org.example.voicepitchlooper

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.BufferedOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

/** A bounded-memory disk-backed 48 kHz mono clip. The same PCM is used for analysis and preview. */
internal data class EditorMediaClip(val file: StaffGameBgmFile, val pcm: File,
    val frames: Long, val peaks: FloatArray) {
    val durationMs: Long get() = (frames * 1000.0 / MediaScoreAnalyzer.RATE).roundToLong().coerceAtLeast(1L)
}

internal object EditorMediaDecoder {
    private const val RATE = MediaScoreAnalyzer.RATE
    private const val MAX_FRAMES = 48_000L * 60 * 60 * 3 // 3 hours / ~1 GB PCM cache
    fun decode(context: Context, file: StaffGameBgmFile, check: () -> Unit): EditorMediaClip {
        val dst = File.createTempFile("editor_media_", ".pcm", context.cacheDir)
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
            BufferedOutputStream(dst.outputStream(), 65536).use { output ->
                val waveform = ArrayList<Float>()
                var peak = 0f
                var frames = 0L
                fun write(value: Double) {
                    if (frames % 4096 == 0L) check()
                    check(frames < MAX_FRAMES && (frames % 262144 != 0L || dst.usableSpace > 8L*1024*1024)) { "Media cache limit" }
                    val s = (value.coerceIn(-1.0, 32767.0/32768)*32768).roundToInt()
                    output.write(s and 255); output.write((s shr 8) and 255)
                    peak = max(peak, abs(s/32768f)); frames++
                    if (frames % 960 == 0L) { waveform.add(peak); peak = 0f }
                }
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
                finishSegment(); if(frames%960!=0L)waveform.add(peak)
                check(frames>0) { "No decoded audio" }
                return EditorMediaClip(file,dst,frames,waveform.toFloatArray())
            }
        } catch(e: Throwable) { dst.delete();throw e }
        finally { try { codec?.release() } catch(_:Exception){};extractor.release() }
    }
}

/** Audio and accented metronome are mixed on ONE sample clock, not two asynchronous players. */
internal class EditorMediaPreview(private val clip: EditorMediaClip, private val offsetMs: Long,
    bpm: Double, startMs: Long, private val finished: (Exception?) -> Unit) {
    private val rate=MediaScoreAnalyzer.RATE
    private val mediaStart=offsetMs*48
    private val start=startMs*48
    private val end=max(start,mediaStart+clip.frames)
    private val beatFrames=rate*60.0/bpm
    @Volatile private var stopped=false
    @Volatile private var track: AudioTrack?=null
    @Volatile private var lastPosition=start
    fun positionMs(): Double {
        val frame=try { track?.playbackHeadPosition?.toLong()?.and(0xffffffffL) } catch(_:Exception){null}
        if(frame!=null)lastPosition=(start+frame).coerceAtMost(end)
        return lastPosition/48.0
    }
    fun stop(){ stopped=true;try{track?.pause()}catch(_:Exception){} }
    fun start(){Thread({run()},"editor-media-preview").start()}
    private fun run(){
        var output:AudioTrack?=null;var failure:Exception?=null
        try {
            if(stopped || end<=start)return
            val minBuffer=AudioTrack.getMinBufferSize(rate,AudioFormat.CHANNEL_OUT_MONO,AudioFormat.ENCODING_PCM_16BIT)
            check(minBuffer>0)
            val t=AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(max(minBuffer,4800*2)).build()
            output=t;track=t;check(t.state==AudioTrack.STATE_INITIALIZED)
            val buffer=ShortArray(960);val bytes=ByteArray(1920)
            val click=Array(2){k->ShortArray(2496){i->
                val env=min(1.0,min(i/144.0,(2495-i)/336.0)).coerceAtLeast(0.0)
                (sin(2*PI*(if(k==0)880 else 660)*i/rate)*(.5-.5*cos(PI*env))*9000).roundToInt().toShort()
            }}
            RandomAccessFile(clip.pcm,"r").use { pcm ->
                var at=start
                if(stopped)return
                t.play()
                while(!stopped&&at<end){
                    val n=min(buffer.size.toLong(),end-at).toInt();buffer.fill(0)
                    val lo=max(at,mediaStart);val hi=min(at+n,mediaStart+clip.frames)
                    if(hi>lo){val length=(hi-lo).toInt();pcm.seek((lo-mediaStart)*2);pcm.readFully(bytes,0,length*2)
                        for(i in 0 until length)buffer[(lo-at).toInt()+i]=((bytes[2*i].toInt() and 255) or (bytes[2*i+1].toInt() shl 8)).toShort()
                    }
                    for(i in 0 until n){val frame=at+i
                        val beat=floor(frame/beatFrames).toLong();val since=(frame-(beat*beatFrames).roundToLong()).toInt()
                        val c=if(since in click[0].indices)click[if(Math.floorMod(beat,4L)==0L)0 else 1][since].toInt() else 0
                        buffer[i]=(buffer[i]*.70+c).roundToInt().coerceIn(-32768,32767).toShort()
                    }
                    var sent=0;while(!stopped&&sent<n){val written=t.write(buffer,sent,n-sent,AudioTrack.WRITE_BLOCKING);if(stopped)break;check(written>0);sent+=written}
                    at+=sent
                }
                // A disconnected or stalled route must not leave a worker alive forever.
                var lastHead = positionMs(); var lastAdvance = System.nanoTime()
                while(!stopped && lastHead*48<end-.5) {
                    Thread.sleep(10)
                    val head=positionMs()
                    if(head>lastHead) { lastHead=head;lastAdvance=System.nanoTime() }
                    check(System.nanoTime()-lastAdvance<5_000_000_000L) { "Media playback stalled" }
                }
            }
        }catch(e:Exception){if(!stopped)failure=e}
        finally { track=null;try{output?.release()}catch(_:Exception){};if(!stopped)finished(failure) }
    }
}
