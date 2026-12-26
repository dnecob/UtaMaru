package org.example.voicepitchlooper

import kotlin.math.*

/** Single producer, single consumer. Indices are relative to audible media start. */
internal class TrainingEcho {
    private val ref = FloatArray(131072)
    private val mic = FloatArray(8192)

    @Volatile private var ready = 0L
    @Volatile private var cursor = 0L
    @Volatile var stopped = false
    private var written = 0L
    fun put(v: Double) {
        if (written % 1024L == 0L) {
            ready = written
            while (!stopped && written > cursor + 48000) Thread.sleep(10)
            check(!stopped)
        }
        ref[written.toInt() and 131071] = v.toFloat().coerceIn(-1f,1f)
        written++
    }
    fun finish() { ready = written }
    private var lag = -1
    private var next = 6144L
    private var candidate = -1
    private fun align(end: Int) {
        // Compare changes over 8 samples to reduce the dominance of sustained bass.
        val start = end - 5760
        var yy = 1e-8f
        for (i in start until end step 8) {
            val y = mic[i and 8191] - mic[(i-8) and 8191]
            yy += y*y
        }
        if (yy < 0.00001f) return
        fun score(d: Int): Float {
            var xy = 0f
            var xx = 1e-8f
            var i = start
            while (i < end) {
                val x = ref[(i+4800-d) and 131071] - ref[(i+4800-d-8) and 131071]
                xy += x * (mic[i and 8191] - mic[(i-8) and 8191])
                xx += x*x
                i += 8
            }
            return abs(xy)/sqrt(xx*yy)
        }
        var best = 0f
        var pos = 0
        // 48 kHz: d includes the 100 ms lookahead, so search -100..+1000 ms.
        val limit = min(4800 + 1000 * 48, start + 4800 - 8)
        for (d in 0..limit step 8) {
            val c = score(d)
            if (c > best) { best = c; pos = d }
        }
        for (d in max(0,pos-8)..min(limit,pos+8)) {
            val c = score(d)
            if (c > best) { best = c; pos = d }
        }
        // A single repeated musical phrase can produce a spurious remote peak.
        if (best < .20f || (lag >= 0 && abs(pos-lag) <= 160)) {
            candidate = -1
            return
        }
        if (lag >= 0 && best < .80f && (candidate < 0 || abs(pos-candidate) > 160)) {
            candidate = pos
            return
        }
        candidate = -1

        resetDelay(pos)
    }
    private fun resetDelay(pos:Int) {
        lag = pos
        // Phase estimates are valid only for the current delay.
        xx.fill(0.0); yyPower.fill(0.0); crossR.fill(0.0); crossI.fill(0.0)
        frames = 0
        release = TrainingRelease()
    }
    companion object { const val DELAY = 2048 }
    private val n = DELAY
    private val half = n/2
    private val win = DoubleArray(n) { sin(PI*(it+.5)/n) }
    private val cosTable = DoubleArray(half) { cos(2*PI*it/n) }
    private val sinTable = DoubleArray(half) { sin(2*PI*it/n) }
    private val r = DoubleArray(n)
    private val im = DoubleArray(n)
    private val x = DoubleArray(half+1)
    private val xr = DoubleArray(half+1)
    private val xi = DoubleArray(half+1)
    private val xx = DoubleArray(half+1)
    private val yyPower = DoubleArray(half+1)
    private val crossR = DoubleArray(half+1)
    private val crossI = DoubleArray(half+1)
    private var frames = 0
    private val history = DoubleArray(half+1)
    private val level = DoubleArray(half+1)
    private val weight = DoubleArray(half+1)
    private var release = TrainingRelease()
    private val tailGain = DoubleArray(half+1)
    private val gains = DoubleArray(half+1)
    private val out = DoubleArray(n)
    private var seen = 0
    private fun fft(inverse: Boolean) = transform(inverse,r,im,cosTable,sinTable,11)
    private fun transform(inverse: Boolean, r: DoubleArray, im: DoubleArray, cosTable: DoubleArray, sinTable: DoubleArray, bits:Int) {
        val n=r.size; val half=n/2
        for(i in 0 until n) {
            val j = Integer.reverse(i) ushr (32-bits)
            if(i<j) {
                val a=r[i]; r[i]=r[j];r[j]=a
                val b=im[i];im[i]=im[j];im[j]=b
            }
        }
        var h=1
        while(h<n) {
            val step=half/h
            for(k in 0 until h) {
                val c=cosTable[k*step]
                val s=if(inverse) sinTable[k*step] else -sinTable[k*step]
                var i=k
                while(i<n) {
                    val j=i+h
                    val a=c*r[j]-s*im[j];val b=c*im[j]+s*r[j]
                    r[j]=r[i]-a;im[j]=im[i]-b
                    r[i]+=a;im[i]+=b
                    i+=2*h
                }
            }
            h*=2
        }
    }
    // Sweep one 3584-sample lag range per hop. Phase-only correlation
    // prevents loud pitched notes from hiding the broadband arrival.
    private val pr = DoubleArray(8192)
    private val pi = DoubleArray(8192)
    private val mr = DoubleArray(8192)
    private val mi = DoubleArray(8192)
    private val pc = DoubleArray(4096) { cos(PI*it/4096) }
    private val ps = DoubleArray(4096) { sin(PI*it/4096) }
    private var sweep = 0
    private var peak = 0.0
    private var location = -1
    private val peaks = IntArray(10) { -1 }
    private var peakSlot = 0
    private var locked = false
    private var misses = 0
    private var weakFrames = 0
    private var rapid = false
    private fun verify(end:Int) {
        val hi = sweep+3583+256
        val base = end-4096+4800-hi
        if(base>=0 && base+8192<=ready) {
            for(i in 0 until 8192) {
                pr[i]=ref[(base+i) and 131071].toDouble()
                mr[i]=if(i<4096) mic[(end-4096+i) and 8191].toDouble() else 0.0
            }
            pi.fill(0.0);mi.fill(0.0)
            transform(false,pr,pi,pc,ps,13)
            transform(false,mr,mi,pc,ps,13)
            for(i in pr.indices) {
                val a=pr[i]*mr[i]+pi[i]*mi[i]
                val b=pi[i]*mr[i]-pr[i]*mi[i]
                val scale=1.0/(sqrt(a*a+b*b)+.01)
                pr[i]=a*scale;pi[i]=b*scale
            }
            transform(true,pr,pi,pc,ps,13)
            for(j in max(256,hi-52800)..hi-sweep) {
                val v=abs(pr[j])/8192
                if(v>peak) {peak=v;location=hi-j}
            }
        }
        sweep+=3584
        if(sweep<=52800) return
        var votes=0
        for(previous in peaks) if(previous>=0 && abs(previous-location)<=56) votes++
        if(peak>.018 && votes>=2) {
            if(lag<0 || abs(lag-location)>160) resetDelay(location)
            locked=true; misses=0
        } else if(++misses>=12) locked=false
        peaks[peakSlot]=if(peak>.018) location else -1
        peakSlot=(peakSlot+1)%peaks.size
        peak=0.0; sweep=0
    }
    private fun power(k:Int) = r[k]*r[k]+im[k]*im[k]
    // Compare the instantaneous cross spectrum with the learned path.
    // A positive shift means the current echo arrived later. Rotate the
    // current reference into the learned path's time base, then move the
    // next reference window by the same amount. Never rotate both.
    private val phaseR = DoubleArray(half+1)
    private val phaseI = DoubleArray(half+1)
    private fun follow(end: Int) {
        if (frames < 4) return
        var bins = 0
        for (k in 8..360) {
            val a = xr[k]*r[k]+xi[k]*im[k]
            val b = xr[k]*im[k]-xi[k]*r[k]
            val u = crossR[k]
            val v = crossI[k]
            val norm = sqrt((a*a+b*b)*(u*u+v*v))
            if (norm < .00001 || u*u+v*v < .16*xx[k]*yyPower[k]) {
                phaseR[k]=0.0; phaseI[k]=0.0
            } else {
                phaseR[k]=(a*u+b*v)/norm
                phaseI[k]=(b*u-a*v)/norm
                bins++
            }
        }
        if (bins < 25) return
        var best = 0.0
        var baseline = 0.0
        var shift = 0
        for (d in -12..12) {
            var sum = 0.0
            for (k in 8..360) {
                val j = (k*d) and (n-1)
                val h = j and (half-1)
                val value = phaseR[k]*cosTable[h]-phaseI[k]*sinTable[h]
                sum += if(j<half) value else -value
            }
            if (d == 0) baseline = sum
            if (sum > best) { best=sum; shift=d }
        }
        if (shift==0 || best < .26*bins || best-baseline < .012*bins) return
        val updated = lag+shift
        if (updated !in 0..52800 || end-n+4800-updated<0 || end.toLong()+4800-updated>ready) return
        lag = updated
        for (k in x.indices) {
            val j = (k*shift) and (n-1)
            val h = j and (half-1)
            val c = if(j<half) cosTable[h] else -cosTable[h]
            val s = if(j<half) sinTable[h] else -sinTable[h]
            val real = xr[k]
            xr[k]=real*c+xi[k]*s
            xi[k]=xi[k]*c-real*s
        }
    }
    private fun render(end:Int) {
        val start=end-n
        if(lag<0 || end.toLong()+4800-lag>ready || start+4800-lag<0) {
            for(i in 0 until n) out[i]+=mic[(start+i) and 8191]*win[i]*win[i]
            return
        }
        for(i in 0 until n) r[i]=ref[(start+i+4800-lag) and 131071]*win[i]
        im.fill(0.0);fft(false)
        for(k in x.indices) {
            xr[k]=r[k]; xi[k]=im[k]
            val p=power(k)
            x[k]=max(p,history[k]*.45)
            history[k]=x[k]
        }
        for(i in 0 until n) r[i]=mic[(start+i) and 8191]*win[i]
        im.fill(0.0);fft(false)
        follow(end)
        frames++
        // Complex coherence across frames. Do not infer an echo from a
        // single coincident note. Track the complex speaker path per bin.
        for(k in x.indices) {
            xx[k]=.88*xx[k]+xr[k]*xr[k]+xi[k]*xi[k]
            yyPower[k]=.88*yyPower[k]+power(k)
            crossR[k]=.88*crossR[k]+xr[k]*r[k]+xi[k]*im[k]
            crossI[k]=.88*crossI[k]+xr[k]*im[k]-xi[k]*r[k]
        }
        var residualPower = 0.0
        var activeBins = 0
        var coherenceSum = 0.0
        for(k in x.indices) {
            var a=0.0; var b=0.0
            for(j in max(0,k-2)..min(half,k+2)) {a+=x[j];b+=power(j)}
            val coherence=((crossR[k]*crossR[k]+crossI[k]*crossI[k]) /
                (xx[k]*yyPower[k]+1e-9)).coerceIn(0.0,1.0)
            if (k in 8..360 && xx[k] > .02 && yyPower[k] > .001) {
                activeBins++
                coherenceSum += coherence
            }
            val confidence=((coherence-.10)/.40).coerceIn(0.0,1.0)
            if(a>.015 && frames>=4 && confidence>.2) {
                val ratio=(b/a).coerceIn(.000001,400.0)
                val speed=if(weight[k]<8) 1.0/(weight[k]+1) else if (ratio > level[k]*4) .0001 else if (ratio > level[k]) .008 else .035
                val v=if(weight[k]==0.0) ratio else ratio.coerceIn(level[k]*.1,level[k]*3)
                level[k]+=speed*(v-level[k])
                weight[k]++
            }
            val expected=(x[k]+.12*a)*level[k]
            val direct=if(frames>=5 && a>.001) confidence*coherence else 0.0
            val attenuation=max(min(.09+.91*confidence,2.5*expected/(power(k)+.000001)),2.2*direct)
            gains[k]=max(.025,1.0-attenuation)
            // Strengthen only bins supported by learned backing energy.
            val backing = if (weight[k]>=4 && a>.001)
                min(.85,1.8*expected/(power(k)+.000001)) else 0.0
            tailGain[k] = 1.0-backing
            // Subtract only the part predictable from the media.
            val scale=if(frames>=5 && a>.001) .85*confidence/(xx[k]+.0001) else 0.0
            val rRef=xr[k]
            xr[k]=(crossR[k]*xr[k]-crossI[k]*xi[k])*scale
            xi[k]=(crossR[k]*xi[k]+crossI[k]*rRef)*scale
        }
        // Estimate normal output before extra attenuation so it cannot
        // keep its own release gate closed when singing resumes.
        for(k in x.indices) {
            val real = r[k]-xr[k]
            val imag = im[k]-xi[k]
            residualPower += (real*real+imag*imag)*gains[k]*gains[k]
        }
        val tail = release.update(4.0*residualPower/(n*n), half)
        if (tail) for (k in x.indices) gains[k] *= tailGain[k]
        for(k in x.indices) {
            val g=(2*gains[k]+gains[max(0,k-1)]+gains[min(half,k+1)])*.25
            r[k]=(r[k]-xr[k])*g;im[k]=(im[k]-xi[k])*g
            if(k in 1 until half) { r[n-k]=r[k]; im[n-k]= -im[k] }
        }
        // Reuse the existing per-bin statistics. Ignore silence and brief
        // vocal attacks. Hysteresis avoids toggling at the threshold.
        if (locked && frames >= 16 && activeBins >= 24) {
            if (coherenceSum < .135 * activeBins) weakFrames++
            else weakFrames = max(0, weakFrames - 2)
            if (weakFrames >= 10) rapid = true
            if (weakFrames == 0) rapid = false
            if (weakFrames >= 32) {
                locked = false
                peaks.fill(-1)
                candidate = -1
                sweep = 0
                peak = 0.0
                next = end.toLong()
            }
        } else {
            weakFrames = 0
            rapid = false
        }
        fft(true)
        for(i in 0 until n) out[i]+=r[i]*win[i]/n
    }
    fun process(pcm:ShortArray,count:Int,at:Long) {
        cursor=at+count
        for(i in 0 until count) {
            val now=(at+i).toInt()
            mic[now and 8191]=pcm[i]/32768f
            val slot=seen and (half-1)
            pcm[i]=(out[slot]*32768).roundToInt().coerceIn(-32768,32767).toShort()
            out[slot]=out[slot+half];out[slot+half]=0.0
            seen++
            if(seen%half==0) {
                val end=now+1
                if(!locked && end>=next && end+4800<=ready) {
                    align(end)
                    next=end.toLong()+if(lag<0)5760 else 14400
                }
                if(end>=4096 && end+4800<=ready && (!locked || rapid || (seen and 8191) == 0)) verify(end)
                render(end)
            }
        }
    }
}
