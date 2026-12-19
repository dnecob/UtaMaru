package org.example.voicepitchlooper

import java.io.RandomAccessFile
import kotlin.math.*

/** Offline monophonic score import. All times are on the decoded 48 kHz sample clock. */
internal object MediaScoreAnalyzer {
    const val RATE = 48000
    private const val FFT = 32768
    private const val LOW = 24
    private const val COUNT = 72
    private const val WINDOW = 4096
    private val grid = DoubleArray(288) { 440.0 * 2.0.pow((24 + it / 4.0 - 69) / 12) }
    private val gridNote = IntArray(288) { Math.rint(24 + it / 4.0).toInt() }
    private val transition = Array(COUNT) { i -> DoubleArray(COUNT) { j ->
        val d = abs(i-j)
        .028 * min(d,12) + (if(d in 11..13) .18 else 0.0) + (if(d>=22) .25 else 0.0)
    } }
    data class Result(val cells: IntArray, val slots: Int) {
        fun exactNotes(): List<ScoreNote> {
            val result = ArrayList<ScoreNote>(cells.size * slots)
            for (p in cells) {
                val note = if (p < 0) ScoreNote("休符", null) else
                    ScoreParser.parse(arrayOf("C","C#","D","D#","E","F","F#","G","G#","A","A#","B")[p%12]+(p/12-1)).single()
                repeat(slots) { result.add(note) }
            }
            return result
        }
        fun scoreNotes(): List<ScoreNote> = ScoreParser.completeMeasures(exactNotes())
    }
    /** Input is headerless mono signed little-endian PCM16 at 48kHz. */
    fun analyze(pcm: RandomAccessFile, bpm: Double, slots: Int, offsetMs: Long, threshold: Double,
                checkCancelled: () -> Unit = {}, progress: (Int) -> Unit = {}): Result =
        analyzeCells(pcm, bpm, slots, offsetMs, threshold, 0, null, checkCancelled, progress)

    /** Same detector on the absolute score grid, but only within the chosen existing cells.
     * Unlike full generation, a wholly silent/out-of-media selection is a valid result. */
    fun analyzeRange(pcm: RandomAccessFile, bpm: Double, slots: Int, offsetMs: Long, threshold: Double,
                     firstSlot: Int, endSlotExclusive: Int,
                     checkCancelled: () -> Unit = {}, progress: (Int) -> Unit = {}): Result {
        require(slots in listOf(1,2,4) && firstSlot >= 0 && endSlotExclusive <= ScoreParser.MAX_BEATS &&
            firstSlot < endSlotExclusive && firstSlot % slots == 0 && endSlotExclusive % slots == 0)
        return analyzeCells(pcm, bpm, slots, offsetMs, threshold, firstSlot / slots,
            (endSlotExclusive - firstSlot) / slots, checkCancelled, progress)
    }

    private fun analyzeCells(pcm: RandomAccessFile, bpm: Double, slots: Int, offsetMs: Long, threshold: Double,
                             firstCell: Int, requestedCount: Int?, checkCancelled: () -> Unit,
                             progress: (Int) -> Unit): Result {
        require(bpm in 10.0..200.0 && slots in listOf(1,2,4)  && threshold in .001.. .1)
        val cell = RATE * 60.0 * slots / (bpm * 4)
        // Positive offset: media starts after score zero; negative: discard its lead-in.
        val origin = -offsetMs * 48
        val total = pcm.length()/2
        val count = requestedCount ?: run {
            require(origin < total) { "Offset is beyond the audio" }
            ceil((total-origin)/cell).toInt()
        }
        require(count in 1..ScoreParser.MAX_BEATS/slots && firstCell >= 0 &&
            firstCell + count <= ScoreParser.MAX_BEATS/slots) { "Audio is too short or exceeds the score limit" }
        val window = min(WINDOW, floor(cell * .8).toInt()).let { it - it%2 }
        val shorts = ShortArray(window)
        val bytes = ByteArray(window*2)
        fun read(i: Int) {
            // Keep the exact original rounding even at fractional BPM / late selections.
            val absoluteCell = firstCell + i
            val start = origin + (absoluteCell*cell).roundToLong()
            val end = origin + ((absoluteCell+1)*cell).roundToLong()
            val at = start+(end-start-window)/2
            // Zero-pad outside media; never read any audio before score zero.
            val lo = maxOf(at, 0L, origin)
            val hi = minOf(at+window, total)
            bytes.fill(0)
            if (hi > lo) {
                pcm.seek(lo*2)
                pcm.readFully(bytes, ((lo-at)*2).toInt(), ((hi-lo)*2).toInt())
            }
            for(j in shorts.indices) shorts[j] = ((bytes[j*2].toInt() and 255) or (bytes[j*2+1].toInt() shl 8)).toShort()
        }
        val detector = PitchDetector(downsampleFactor=1,minHz=30.0,maxHz=2000.0,analysisRate=48000.0,
            minRms=.001,yinThreshold=.20,yinFallbackThreshold=.30,analysisWindowSize=window,octaveCorrection=true)
        val review = RecordingOctaveReview()
        val raw = IntArray(count){-1}; val yin = IntArray(count){-1}; val hz = DoubleArray(count){Double.NaN}
        val rms = DoubleArray(count)
        for(i in 0 until count) {
            checkCancelled(); read(i)
            var ss=0.0
            for(j in shorts.indices step 2) { val x=(shorts[j].toDouble()+shorts[j+1])/65536; ss+=x*x }
            rms[i]=sqrt(ss/(window/2))
            detector.push(shorts,window); val h=detector.detect(); hz[i]=h?:Double.NaN
            val note=MelodyPitchQuantizer.noteFromHz(h); raw[i]=note?:-1; yin[i]=raw[i]
            val prior=review.previousHz
            val alt=if(h!=null&&prior!=null&&note!=null) detector.recordingOctaveAlternative(h,prior) else null
            review.add(i,h,note,MelodyPitchQuantizer.noteFromHz(alt))
            if(i%8==0)progress(i*45/count)
        }
        review.applyCorrections { i,p -> yin[i]=p?:-1 }
        val old=yin.copyOf(); val a=Array(count){DoubleArray(COUNT)}; val b=Array(count){DoubleArray(COUNT)}
        val bestF=Array(count){DoubleArray(COUNT)}
        val spectrum=Spectrum(window)
        for(i in 0 until count) {
            checkCancelled()
            if(rms[i]<threshold) old[i]=-1
            if(old[i]>=0) {
                read(i); val peaks=spectrum.peaks(shorts)
                if(raw[i]==old[i] && hz[i].isFinite()) old[i]=spectralCorrect(old[i],hz[i],peaks)
                harmonicScores(peaks,a[i],b[i],bestF[i])
            }
            if(i%8==0)progress(45+i*40/count)
        }
        val path=selectPath(old,a,checkCancelled)
        fun evidence(i:Int,q:Int,cut:Double): Evidence {
            checkCancelled();read(i);return evidence(spectrum.peaks(shorts),bestF[i][q-LOW],cut)
        }
        // Stage 1: runs of high notes bracketed by lower notes with independent odd partials.
        val first=path.copyOf(); var i=0
        while(i<count) {
            checkCancelled()
            if(path[i]<0){i++;continue}
            var j=i+1;while(j<count&&path[j]==path[i])j++
            val p=path[i];val q=p-12
            val l=context(path,max(0,i-5),i,true,3);val r=context(path,j,min(count,j+5),false,3)
            if(q>=LOW&&l!=null&&r!=null&&p-max(l,r)>=7&&abs(p-l)+abs(p-r)-abs(q-l)-abs(q-r)>=7) {
                var support=0;var ok=true
                for(t in i until j) {
                    val ar=ratio(a[t],q,p);val br=ratio(b[t],q,p);val ev=evidence(t,q,.035)
                    if(ar>=.75&&br>=1.05&&ev.fraction>=.025&&ev.count>=3&&ev.coverage>=.25)support++
                    if(ar<.70||ev.fraction<.015)ok=false
                }
                if(ok&&support.toDouble()/(j-i)>=.8)for(t in i until j)first[t]=q
            }
            i=j
        }
        // Stage 2: single-cell upper-octave excursions (the final accepted experiment).
        val out=first.copyOf()
        for(t in 1 until count-1) {
            checkCancelled();val p=first[t];if(p<60||p==first[t-1]||p==first[t+1])continue
            val left=first.sliceArray(max(0,t-3) until t).filter{it>=0};val right=first.sliceArray(t+1 until min(count,t+4)).filter{it>=0}
            if(left.size<2||right.size<2)continue
            val l=median(left);val r=median(right);if(p-max(l,r)<5)continue
            val q=p-12;val ar=ratio(a[t],q,p);val br=ratio(b[t],q,p);val ev=evidence(t,q,.025)
            val imp=abs(p-l)+abs(p-r)-abs(q-l)-abs(q-r)
            val spectral=ar>=.70&&br>=.90&&ev.fraction>=.012&&ev.count>=3&&ev.coverage>=.32&&imp>=2
            val strong=p-max(l,r)>=10&&imp>=12&&ar>=.65&&br>=.80&&ev.fraction>=.003&&ev.count>=1&&ev.coverage>=.65&&(yin[t]==q||yin[t]==p-24)
            val tie=imp>=0&&ar>=.77&&br>=1.05&&ev.fraction>=.06&&ev.count>=3&&ev.coverage>=.32&&yin[t]==q
            if(spectral||strong||tie)out[t]=q
        }
        progress(100);return Result(out,slots)
    }
    /** A fresh single-cell estimate at the requested boundary. The 40 ms
     * window is entirely inside the selected division, with its centre 20 ms
     * from that edge. Do not use neighbouring notes as pitch priors here: the
     * user is explicitly asking for an independent second opinion. */
    fun redetect(pcm: RandomAccessFile, bpm: Double, slots: Int, firstSlot: Int,
                 offsetMs: Long, threshold: Double, fromLeft: Boolean): Int? {
        require(bpm in 10.0..200.0 && slots in listOf(1,2,4) &&
            firstSlot in 0..ScoreParser.MAX_BEATS-slots && firstSlot%slots==0 && threshold in .001.. .1)
        val slotSamples = RATE * 15.0 / bpm
        val origin = -offsetMs * 48
        val left = origin + (firstSlot * slotSamples).roundToLong()
        val right = origin + ((firstSlot+slots)*slotSamples).roundToLong()
        val inset = RATE * 20 / 1000
        val center = if (fromLeft) left+inset else right-inset
        val window = inset*2
        val start = center-inset
        val total = pcm.length()/2
        if (center !in 0 until total || center < origin) return null
        val lo = maxOf(start, left, 0L, origin)
        val hi = minOf(start+window, right, total)
        if (hi<=lo) return null
        val bytes = ByteArray(window*2)
        pcm.seek(lo*2)
        pcm.readFully(bytes, ((lo-start)*2).toInt(), ((hi-lo)*2).toInt())
        val samples = ShortArray(window) { j ->
            ((bytes[j*2].toInt() and 255) or (bytes[j*2+1].toInt() shl 8)).toShort()
        }
        var ss=0.0
        for (j in samples.indices step 2) {
            val x=(samples[j].toDouble()+samples[j+1])/65536
            ss+=x*x
        }
        if (sqrt(ss/(window/2)) < threshold) return null
        val detector=PitchDetector(downsampleFactor=1,minHz=30.0,maxHz=2000.0,analysisRate=48000.0,
            minRms=.001,yinThreshold=.20,yinFallbackThreshold=.30,analysisWindowSize=window,octaveCorrection=true)
        detector.push(samples,window)
        val hz=detector.detect() ?: return null
        val raw=MelodyPitchQuantizer.noteFromHz(hz) ?: return null
        val peaks=Spectrum(window).peaks(samples)
        val candidate=spectralCorrect(raw,hz,peaks)
        val a=DoubleArray(COUNT); val b=DoubleArray(COUNT); val best=DoubleArray(COUNT)
        harmonicScores(peaks,a,b,best)
        return selectPath(intArrayOf(candidate),arrayOf(a)) {}.single().takeIf { it in LOW until LOW+COUNT }
    }

    private fun ratio(v:DoubleArray,q:Int,p:Int)=v[q-LOW]/max(v[p-LOW],1e-9)
    private fun median(v:List<Int>):Double { val s=v.sorted();return (s[(s.size-1)/2]+s[s.size/2])/2.0 }
    private fun context(n:IntArray,from:Int,to:Int,last:Boolean,limit:Int):Double? {
        val a=n.sliceArray(from until to).filter{it>=0};if(a.isEmpty())return null
        return median(if(last)a.takeLast(limit) else a.take(limit))
    }
    private data class Peak(val f:Double,val refined:Double,val amp:Double)
    private class Spectrum(window:Int) {
        private val re=DoubleArray(FFT);private val im=DoubleArray(FFT)
        private val hann=DoubleArray(window){.5-.5*cos(2*PI*it/(window-1))}
        private val reversal=IntArray(FFT){Integer.reverse(it) ushr (32-15)}
        private val co=DoubleArray(FFT/2){cos(-2*PI*it/FFT)};private val si=DoubleArray(FFT/2){sin(-2*PI*it/FFT)}
        private val mag=DoubleArray(FFT/2+1)
        fun peaks(x:ShortArray):List<Peak> {
            re.fill(0.0);im.fill(0.0);val mean=x.sumOf{it.toDouble()}/x.size
            for(i in x.indices)re[reversal[i]]=(x[i]-mean)*hann[i]/32768
            var len=2
            while(len<=FFT) { val half=len/2;val stride=FFT/len
                for(base in 0 until FFT step len)for(j in 0 until half){
                    val u=base+j;val v=u+half;val k=j*stride
                    val tr=re[v]*co[k]-im[v]*si[k];val ti=re[v]*si[k]+im[v]*co[k]
                    re[v]=re[u]-tr;im[v]=im[u]-ti;re[u]+=tr;im[u]+=ti
                };len*=2
            }
            var peak=0.0;for(i in mag.indices){mag[i]=hypot(re[i],im[i]);peak=max(peak,mag[i])}
            if(peak<=1e-15)return emptyList()
            val out=ArrayList<Peak>()
            for(i in 1 until mag.lastIndex){val f=i*RATE.toDouble()/FFT
                if(f<45||f>6500||mag[i]<.025*peak||mag[i]<=mag[i-1]||mag[i]<=mag[i+1])continue
                val l=ln(max(mag[i-1],1e-15));val m=ln(max(mag[i],1e-15));val u=ln(max(mag[i+1],1e-15))
                val delta=(.5*(l-u)/(l-2*m+u+1e-15)).coerceIn(-.5,.5)
                out.add(Peak(f,(i+delta)*RATE/FFT,mag[i]/peak))
            };return out
        }
    }
    private data class Stats(val coverage:Double,val odd:Double,val base:Double,val higher:Double,val oddHigher:Double)
    private fun stats(peaks:List<Peak>,h:Double):Stats {
        var total=0.0;var c=0.0;var o=0.0;var b=0.0;var hh=0.0;var oh=0.0
        for(p in peaks){val w=p.amp*p.amp;total+=w;val n=Math.rint(p.f/h).toInt()
            if(n<1||abs(p.f-n*h)>max(13.0,p.f*.018))continue
            c+=w;if(n%2==1)o+=w;if(n==1)b+=w;else{hh+=w;if(n%2==1)oh+=w}
        };val d=max(total,1e-12);return Stats(c/d,o/d,b/d,hh/d,oh/d)
    }
    private fun spectralCorrect(note:Int,h:Double,all:List<Peak>):Int {
        val peaks=all.filter{it.f in 60.0..6000.0&&it.amp>=.05};if(peaks.isEmpty())return note
        val c=stats(peaks,h);var best=0
        for(j in 1..2){val high=h*(1 shl j);if(high>2000||note+12*j>95)break
            val l=stats(peaks,high/2);val u=stats(peaks,high)
            if(l.coverage>=.78&&u.coverage>=.75&&u.coverage>=l.coverage*.82&&l.odd<=l.coverage*.18&&l.base<=.025&&u.oddHigher>=.024&&u.higher>=.10&&u.odd>=.06)best=j else break
        }
        if(best==0)for(j in 1..2){val alt=h/(1 shl j);if(alt<60||note-12*j<24)break
            val l=stats(peaks,alt);if(l.coverage>=.80&&l.coverage-c.coverage>=.20&&l.odd>=.17&&l.oddHigher>=.04&&c.coverage<=.70){best=-j;break}
        };return note+12*best
    }
    private fun harmonicScores(all:List<Peak>,a:DoubleArray,b:DoubleArray,best:DoubleArray) {
        val peaks=all.filter{it.amp>=.045}.sortedByDescending{it.amp}.take(50)
        if(peaks.isEmpty())return
        val maxAmp=peaks.maxOf{it.amp};val weights=DoubleArray(peaks.size){(peaks[it].amp/maxAmp).pow(1.3)};val sum=weights.sum()
        val h55=DoubleArray(21){if(it==0)0.0 else it.toDouble().pow(-.55)};val h28=DoubleArray(21){if(it==0)0.0 else it.toDouble().pow(-.28)}
        for(k in grid.indices){val note=gridNote[k]-LOW;if(note !in a.indices)continue
            val f=grid[k];var cov=0.0;var s=0.0;var t=0.0;var cnt=0
            for(j in peaks.indices){val fp=peaks[j].refined;val h=max(1,Math.rint(fp/f).toInt());if(h>20)continue
                val err=(fp-f*h)/max(6.0,fp*.012);val align=exp(-.5*err*err);val w=align*weights[j]
                cov+=w;s+=w*h55[h];t+=w*h28[h];if(align>.45&&weights[j]>.055)cnt++
            };cov/=sum
            val factor=.60+.40*min(cnt/3.0,1.0)
            val valid=cnt>=2||cov>=.68
            val aa=if(valid)s/sum*factor*(.65+.35*cov) else 0.0
            val bb=if(valid)t/sum*factor*cov.pow(1.2) else 0.0
            if(best[note]==0.0||aa>a[note]){a[note]=aa;best[note]=f};b[note]=max(b[note],bb)
        }
    }
    private data class Evidence(val fraction:Double,val count:Int,val coverage:Double)
    private fun evidence(peaks:List<Peak>,f:Double,cut:Double):Evidence {
        if(f<=0)return Evidence(0.0,0,0.0)
        var all=0.0;var good=0.0;var odd=0.0;var cnt=0
        for(p in peaks){if(p.amp<=cut)continue;val w=p.amp*p.amp;all+=w;val h=Math.rint(p.f/f).toInt()
            if(h in 1..20&&abs(p.f-h*f)<max(8.0,p.f*.017)){good+=w;if(h%2==1){odd+=w;cnt++}}
        };return Evidence(odd/max(good,1e-12),cnt,good/max(all,1e-12))
    }
    private fun selectPath(old:IntArray,a:Array<DoubleArray>,checkCancelled:()->Unit):IntArray {
        val out=old.copyOf();var i=0
        fun emission(t:Int,p:Int):Double {
            val x=a[t][p];val same=p+LOW==old[t];if(x<.08&&!same)return -20.0
            return ln(max(x/max(a[t].maxOrNull()?:0.0,1e-12),.025))+(if(same).16 else 0.0)
        }
        while(i<old.size){checkCancelled();if(old[i]<0){i++;continue};var j=i+1;while(j<old.size&&old[j]>=0)j++
            var v=DoubleArray(COUNT){emission(i,it)};val back=Array(j-i-1){IntArray(COUNT)}
            for(t in i+1 until j){checkCancelled();val next=DoubleArray(COUNT)
                for(p in 0 until COUNT){var ix=0;var best=Double.NEGATIVE_INFINITY
                    for(q in 0 until COUNT){val s=v[q]-transition[q][p];if(s>best){best=s;ix=q}}
                    back[t-i-1][p]=ix;next[p]=best+emission(t,p)
                };v=next
            }
            var ix=v.indices.maxByOrNull{v[it]}!!;out[j-1]=ix+LOW
            for(t in j-2 downTo i){ix=back[t-i][ix];out[t]=ix+LOW};i=j
        };return out
    }
}
