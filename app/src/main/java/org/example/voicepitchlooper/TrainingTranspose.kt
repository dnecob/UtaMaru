package org.example.voicepitchlooper

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

internal object TrainingTranspose {
    private val names = "C C# D D# E F F# G G# A A# B".split(" ")
    fun ratio(key: Int) = 2.0.pow(key / 12.0)
    fun note(note: ScoreNote, key: Int): ScoreNote {
        val hz = note.frequency ?: return note
        if (key == 0) return note
        val midi = (69 + 12*log2(hz/440.0)).roundToInt()+key
        return ScoreNote(names[Math.floorMod(midi,12)] + (midi/12-1), hz*ratio(key))
    }

    // Time-scale with waveform similarity overlap-add, then resample.
    // Source positions follow absolute output time, never the previous match.
    private const val H = 1200
    private const val SEARCH = 600
    private const val TAPS = 32
    private const val PHASES = 256
    fun convert(input: File, output: File, key: Int, progress: (Int) -> Unit) {
        require(key in -12..12 && key != 0)
        val frames = input.length()/2
        require(frames in 1..((Int.MAX_VALUE-44)/2).toLong())
        val factor = ratio(key)
        val cutoff = .96/max(1.0,factor)
        val kernels = Array(PHASES) { phase ->
            val taps = DoubleArray(TAPS) { k ->
                val d = k - (TAPS/2-1) - phase.toDouble()/PHASES
                val sinc = if (d==0.0) cutoff else sin(PI*cutoff*d)/(PI*d)
                sinc*(.5+.5*cos(2*PI*d/TAPS))
            }
            val sum=taps.sum()
            FloatArray(TAPS) { (taps[it]/sum).toFloat() }
        }
        val header=ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray());putInt(36+frames.toInt()*2);put("WAVEfmt ".toByteArray())
            putInt(16);putShort(1);putShort(1);putInt(48000);putInt(96000)
            putShort(2);putShort(16);put("data".toByteArray());putInt(frames.toInt()*2)
        }
        val raw=FloatArray(16384)
        val wave=FloatArray(8192)
        val prev=FloatArray(H)
        val fade=FloatArray(H) { (.5-.5*cos(PI*it/H)).toFloat() }
        val bytes=ByteArray(H*2)
        input.inputStream().buffered(65536).use { src ->
            output.outputStream().buffered(65536).use { dst ->
                dst.write(header.array())
                var read=0L
                var built=0L
                var pos=0L
                while(pos<frames) {
                    progress((pos*100/frames).toInt())
                    val nominal=(pos/factor).roundToLong()
                    val until=nominal+2*H+SEARCH
                    while(built<until) {
                        val t=built*factor
                        val center=t.toLong()
                        while(read<=center+TAPS/2) {
                            val index=read.toInt() and 16383
                            if (read<frames) {
                                val lo=src.read();val hi=src.read()
                                check(hi>=0)
                                raw[index]=(lo or (hi shl 8)).toShort().toFloat()
                            } else raw[index]=0f
                            read++
                        }
                        val coeff=kernels[((t-center)*PHASES).toInt().coerceIn(0,PHASES-1)]
                        var v=0f
                        for(j in 0 until TAPS) v+=raw[(center.toInt()+j-15) and 16383]*coeff[j]
                        wave[built.toInt() and 8191]=v
                        built++
                    }
                    var start=nominal.toInt()
                    if(pos>0) {
                        var best= -2.0
                        var power=0.0
                        for(j in 0 until H step 6) power+=prev[j]*prev[j]
                        if(power>200.0) {
                            fun tryOffset(delta:Int) {
                                val at=nominal.toInt()+delta
                                var dot=0.0; var norm=1.0
                                for(j in 0 until H step 6) {
                                    val v=wave[(at+j) and 8191]
                                    dot+=v*prev[j];norm+=v*v
                                }
                                val score=dot/sqrt(norm*power)-.06*abs(delta)/SEARCH
                                if(score>best){best=score;start=at}
                            }
                            for(delta in -SEARCH..SEARCH step 6) tryOffset(delta)
                            val around=start-nominal.toInt()
                            for(d in max(-SEARCH,around-5)..min(SEARCH,around+5)) tryOffset(d)
                        }
                    }
                    val count=min(H.toLong(),frames-pos).toInt()
                    for(j in 0 until count) {
                        val v=wave[(start+j) and 8191]
                        val value=if(pos==0L) v else prev[j]+fade[j]*(v-prev[j])
                        val sample=value.roundToInt().coerceIn(-32768,32767)
                        bytes[2*j]=sample.toByte();bytes[2*j+1]=(sample shr 8).toByte()
                        prev[j]=wave[(start+H+j) and 8191]
                    }
                    dst.write(bytes,0,count*2)
                    pos+=count
                }
            }
        }
    }
}
