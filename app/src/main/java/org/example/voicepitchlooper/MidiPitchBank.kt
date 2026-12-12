package org.example.voicepitchlooper

import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.exp
import kotlin.math.PI

/**
 * Event-driven dynamically sized PSOLA renderer at 48kHz.
 * All MIDI parsing, tempo resolution and capacity checks happen before audio startup.
 * Events are processed at exact PCM sample offsets (not rounded to 20ms blocks).
 * Inactive PSOLA slots only ingest the shared mic history; no grain synthesis.
 */
internal class MidiPitchBank(
    sourcePlan: MidiPlaybackPlan,
    maxRatio: Double, minRatio: Double,
    enableShortGapLegato: Boolean = false,
    velocityVolumeEnabled: Boolean = false,
    chordPresenceDb: Int = ChordPresence.DEFAULT_DB
) {
    // Keep the stored MIDI / AB coordinate system at 24kHz for compatibility.
    // Convert only the runtime plan to the 48kHz PCM clock.
    private val plan = MidiPlaybackPlan(
        sourcePlan.notes.map { it.copy(startSample = it.startSample * 2L, endSample = it.endSample * 2L) },
        sourcePlan.edges.map { it.copy(sample = it.sample * 2L) },
        sourcePlan.lengthSamples * 2L, sourcePlan.peakVoices, sourcePlan.partCount, sourcePlan.boostedParts,
        sourcePlan.boostDb)
    private val coherence = SharedPeriodicityCache()
    // Instantiate only the voices required by this prepared song. In particular,
    // normal <=4-voice songs do NOT pay for an unused fifth PSOLA history.
    private val voiceCount = plan.peakVoices.also { count ->
        // A malformed or extremely dense MIDI must not exhaust the Java heap.
        // No fixed voice ceiling: refuse only if the conservative allocation
        // estimate exceeds the available heap budget, before allocating voices.
        val runtime = Runtime.getRuntime()
        val available = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
        val estimate = count.toLong() * 1200L * 1024L + 8L * 1024L * 1024L
        require(estimate <= available) { "MIDIの同時発音数（${count}音）に対してメモリが不足しています。パートを減らしてください" }
    }
    val shifters = Array(voiceCount) { PitchShifter(maxRatio, minRatio, coherence) }
    // Single 48kHz source ring shared by all voices. Repair happens once, before
    // any voice reads the frame, and never overwrites samples read by any voice.
    private val source = if (enableShortGapLegato) FloatArray(65536) else null
    private val sourceVoicing = source?.let { ByteArray(it.size) }
    private val legato = source?.let { ShortGapLegato(it) }
    private var sourceCursor = 0L
    // Merge actual playable note intervals once; contiguous note/part changes
    // do not count as rests. A frame containing any all-part rest is excluded.
    private val activeStarts: LongArray
    private val activeEnds: LongArray
    init {
        val starts = ArrayList<Long>()
        val ends = ArrayList<Long>()
        if (source != null) {
            for (voice in shifters) voice.attachSharedInput(source, sourceVoicing!!)
            for (note in plan.notes.sortedBy { it.startSample }) {
                if (note.endSample <= note.startSample) continue
                if (ends.isNotEmpty() && note.startSample <= ends.last()) {
                    ends[ends.lastIndex] = maxOf(ends.last(), note.endSample)
                } else {
                    starts.add(note.startSample)
                    ends.add(note.endSample)
                }
            }
        }
        activeStarts = starts.toLongArray()
        activeEnds = ends.toLongArray()
    }

    private fun activeThroughout(clock: Long, length: Int, advance: Boolean): Boolean {
        val local = clock % plan.lengthSamples
        val index = activeStarts.binarySearch(local).let { if (it >= 0) it else -it - 2 }
        if (index < 0 || local >= activeEnds[index]) return false
        if (!advance) return true
        val end = local + length
        if (end <= activeEnds[index]) return true
        // A song loop with uninterrupted notes on both sides is not a rest.
        return activeEnds[index] == plan.lengthSamples && end > plan.lengthSamples &&
            activeStarts[0] == 0L && end - plan.lengthSamples <= activeEnds[0]
    }

    private fun prepareSource(input: ShortArray, length: Int, clock: Long, advance: Boolean,
                              inputHz: Double?, futureRms: Double) {

        val ring = source ?: return

        val voiced = inputHz?.takeIf { it.isFinite() && it in 70.0..1000.0 }
        val history = sourceVoicing!!
        val mask = ring.size - 1
        for (i in 0 until length) {
            val idx = (sourceCursor + i).toInt() and mask
            ring[idx] = input[i] / 32768.0f
            history[idx] = if (voiced != null) 1 else 0
        }
        var readThrough = sourceCursor - 8192L - 1
        for (voice in shifters) readThrough = maxOf(readThrough, voice.sourceReadThrough)
        legato!!.inspect(sourceCursor, length, voiced, futureRms, readThrough, history,
            activeThroughout(clock, length, advance))
        sourceCursor += length

    }
    private val filters = Array(voiceCount) { ScoreHighPass(48_000.0) }
    private val dryFilter = ScoreHighPass(48_000.0)
    private val assigned = IntArray(voiceCount) { -1 }
    private val ratios = DoubleArray(voiceCount) { 1.0 }
    var minRequiredRatio = Double.POSITIVE_INFINITY
        private set
    var maxRequiredRatio = Double.NEGATIVE_INFINITY
        private set
    // MIDI uses a convex dB curve reaching +10 dB at 15x.
    // Each voice has its own gain envelope, so low voices are not overboosted
    // when another note in the same chord is shifted upward.
    private val voiceGainEnvelopes = Array(voiceCount) { OutputGainEnvelope() }
    private val voiceHighPitchGains = Array(voiceCount) { v -> HighPitchGainProcessor(voiceGainEnvelopes[v], midiAutoGainCurve = true) }
    private val gainReleaseSilence = DoubleArray(960)
    private val wet = Array(voiceCount) { DoubleArray(960) }
    private val out = DoubleArray(960)
    // Precompute note gains outside the audio loop. Keep both velocity and part
    // gain out of the RMS reference; the ordinary mix remains unchanged.
    private val velocityGains = DoubleArray(plan.notes.size) { i ->
        if (velocityVolumeEnabled) plan.notes[i].velocity.coerceIn(1, 127) / 127.0 else 1.0
    }
    private val gainDeltas = DoubleArray(plan.notes.size) { i ->
        plan.notes[i].partGain * velocityGains[i] - 1.0
    }
    // Compile changing velocity profiles once. OFF and unchanged notes keep
    // the original constant-gain path; no new PSOLA voice or note event.
    private class VelocityProfile(val offsets: LongArray, val gains: DoubleArray)
    private val velocityProfiles = Array(plan.notes.size) { i ->
        val changes = plan.notes[i].velocityChanges
        if (!velocityVolumeEnabled || changes.isEmpty()) null else VelocityProfile(
            LongArray(changes.size) { changes[it].offsetSample * 2L },
            DoubleArray(changes.size) { changes[it].velocity.coerceIn(1, 127) / 127.0 })
    }
    private val hasVelocityAttenuation = velocityGains.any { it != 1.0 } ||
        velocityProfiles.any { profile -> profile?.gains?.any { it != 1.0 } == true }
    private val velocityIndices = IntArray(voiceCount)
    private val currentVelocity = DoubleArray(voiceCount)
    private val targetVelocity = DoubleArray(voiceCount)
    private val velocitySteps = DoubleArray(voiceCount)
    private val velocityRampLeft = IntArray(voiceCount)
    // 20 ms gain-only ramp avoids a waveform discontinuity without retriggering.
    private val velocityRampSamples = 960

    private fun beginVelocity(slot: Int, noteId: Int, local: Long) {
        val profile = velocityProfiles[noteId] ?: return
        val offset = local - plan.notes[noteId].startSample
        var i = 0
        var gain = velocityGains[noteId]
        while (i < profile.offsets.size && profile.offsets[i] <= offset) gain = profile.gains[i++]
        velocityIndices[slot] = i
        currentVelocity[slot] = gain
        targetVelocity[slot] = gain
        velocityRampLeft[slot] = 0
    }

    private fun changingVelocity(slot: Int, noteId: Int, local: Long, profile: VelocityProfile): Double {
        val offset = local - plan.notes[noteId].startSample
        var i = velocityIndices[slot]
        while (i < profile.offsets.size && profile.offsets[i] <= offset) {
            targetVelocity[slot] = profile.gains[i++]
        }
        if (i != velocityIndices[slot]) {
            velocityIndices[slot] = i
            velocitySteps[slot] = (targetVelocity[slot] - currentVelocity[slot]) / velocityRampSamples
            velocityRampLeft[slot] = velocityRampSamples
        }
        if (velocityRampLeft[slot] > 0) {
            currentVelocity[slot] += velocitySteps[slot]
            if (--velocityRampLeft[slot] == 0) currentVelocity[slot] = targetVelocity[slot]
        }
        return currentVelocity[slot]
    }
    val levelReference: DoubleArray? = if (plan.boostedParts.isNotEmpty() || hasVelocityAttenuation) DoubleArray(960) else null
    private val dry = DoubleArray(960)
    // Unpitched consonants are still shared, not summed across voices. Match
    // their strongest velocity-weighted contribution without changing the RMS reference.
    private val dryDelta = if (hasVelocityAttenuation) DoubleArray(960) else null
    private val dryDeltaFilter = if (hasVelocityAttenuation) ScoreHighPass(48_000.0) else null
    // Chord-only presence lift. Separate states for the ordinary mix and
    // boost increment keep the RMS reference and part boosts consistent.
    private val chordPresence = ChordPresence(chordPresenceDb)
    private val boostPresence = ChordPresence(chordPresenceDb)

    private var edgeIndex = 0
    private var previousPosition = -1L
    private var playingNotes = 0
    private val fadeSamples = 480L // original 10ms attack and fixed release
    // Attack must advance with rendered audio, not the musical clock: when
    // pause-on-silence or startup grace freezes score at a note-on event,
    // (clock - note.startSample) stays 0 and otherwise mutes the note forever.
    private val attackElapsed = LongArray(voiceCount)

    // True if a rendered frame crossed a non-rest change in polyphony.
    var chordCountChanged: Boolean = false
        private set

    fun activeCount(): Int = playingNotes
    fun activeCaption(): String = buildString {
        for (slot in assigned.indices) if (assigned[slot] >= 0) {
            if (isNotEmpty()) append('+')
            append(plan.notes[assigned[slot]].label)
        }
        if (isEmpty()) append("休符")
    }

    private fun consume(position: Long) {
        val local = position % plan.lengthSamples
        // Compare absolute loop numbers: a compacted short loop may wrap
        // from an event at local 0 straight to local 0 again.
        if (previousPosition >= 0L &&
            (position < previousPosition || position / plan.lengthSamples != previousPosition / plan.lengthSamples)) {
            // Restart song from the beginning while retaining PSOLA audio history.
            assigned.fill(-1)
            attackElapsed.fill(0L)
            playingNotes = 0
            edgeIndex = 0
        }
        previousPosition = position
        while (edgeIndex < plan.edges.size && plan.edges[edgeIndex].sample <= local) {
            val edge = plan.edges[edgeIndex++]
            if (edge.on) {
                val slot = assigned.indexOfFirst { it < 0 }
                check(slot >= 0) { "MIDI同時発音数が${voiceCount}音の上限を超えました" }
                assigned[slot] = edge.noteIndex
                beginVelocity(slot, edge.noteIndex, local)
                attackElapsed[slot] = 0L
                playingNotes++
            } else {
                val slot = assigned.indexOf(edge.noteIndex)
                if (slot >= 0) { assigned[slot] = -1; attackElapsed[slot] = 0L; playingNotes-- }
            }
        }
    }

    /** Renders exactly length 48kHz samples while the separate score clock may be frozen. */
    fun render(input: ShortArray, length: Int, clock: Long, advance: Boolean,
               inputHz: Double?, minRatio: Double, maxRatio: Double,
               highPassPercent: Int, upcomingInputRms: Double = 0.0): DoubleArray {
        require(length in 0..960 && length <= input.size)
        chordCountChanged = false
        out.fill(0.0, 0, length)
        if (source != null) {
            prepareSource(input, length, clock, advance, inputHz, upcomingInputRms)
        }
        coherence.clear()
        var offset = 0
        while (offset < length) {
            val absolute = clock + if (advance) offset.toLong() else 0L
            val beforeCount = playingNotes
            consume(absolute)
            if (beforeCount > 0 && playingNotes > 0 && beforeCount != playingNotes) {
                chordCountChanged = true
            }
            val local = absolute % plan.lengthSamples
            // End exactly at the next note on/off, or song-loop boundary.
            val toNext = if (!advance) length - offset else {
                val edgeRemaining = if (edgeIndex < plan.edges.size)
                    (plan.edges[edgeIndex].sample - local).coerceAtLeast(1L)
                else Long.MAX_VALUE
                minOf((length - offset).toLong(), edgeRemaining,
                    (plan.lengthSamples - local).coerceAtLeast(1L)).toInt()
            }
            val segment = toNext.coerceAtLeast(1)
            val filterActive = highPassPercent > 0
            var lowHz = Double.POSITIVE_INFINITY
            for (v in shifters.indices) {
                val noteId = assigned[v]
                if (noteId < 0) {
                    shifters[v].advanceIdle(input, segment, offset, inputHz)
                    // Let the previous note's gain envelope return to unity
                    // while this slot is idle, without any output or new allocs.
                    if (voiceGainEnvelopes[v].needsRelease()) {
                        voiceHighPitchGains[v].process(gainReleaseSilence, segment, null)
                    }
                } else {
                    val note = plan.notes[noteId]
                    lowHz = minOf(lowHz, note.hz)
                    if (inputHz != null && inputHz > 0.0) {
                        val requiredRatio = note.hz / inputHz
                        // Include even requests outside the configured range;
                        // clamp ONLY the ratio used by the audio synthesizer.
                        if (requiredRatio.isFinite() && requiredRatio > 0.0) {
                            if (requiredRatio < minRequiredRatio) minRequiredRatio = requiredRatio
                            if (requiredRatio > maxRequiredRatio) maxRequiredRatio = requiredRatio
                        }
                        ratios[v] = requiredRatio.coerceIn(minRatio, maxRatio)
                    }
                    val buf = wet[v]
                    shifters[v].process(input, segment, ratios[v], mute = false,
                        inputFundamentalHz = inputHz, suppressRawFallback = true,
                        reuseChordOutput = true, shareChordDryFallback = true,
                        inputOffset = offset, chordOutput = buf)
                    // Per-note high-pitch compensation happens before the chord
                    // sum and before the single shared unpitched consonant layer.
                    // At <=1x and settled gain this is a true no-op.
                    val boostRatio = if (inputHz != null && inputHz > 0.0) ratios[v] else null
                    if ((boostRatio != null && boostRatio > 1.0) ||
                        voiceGainEnvelopes[v].needsRelease()) {
                        voiceHighPitchGains[v].process(buf, segment, boostRatio)
                    }
                    if (filterActive || filters[v].needsFadeOut()) {
                        filters[v].process(buf, segment, note.hz, highPassPercent)
                    }
                }
            }
            for (i in 0 until segment) {
                val samplePosition = if (advance) clock + offset + i.toLong() else clock
                var value = 0.0
                var boostExtra = 0.0
                var effectiveVoices = 0.0
                var strongestDry = 0.0
                var strongestWeightedDry = 0.0
                for (v in shifters.indices) {
                    val noteId = assigned[v]
                    if (noteId < 0) continue
                    val note = plan.notes[noteId]
                    val localTime = samplePosition % plan.lengthSamples
                    val elapsed = attackElapsed[v].toDouble()
                    val release = ((note.endSample - localTime).toDouble() / fadeSamples).coerceAtLeast(0.0)
                    val fade = minOf(1.0, (elapsed / fadeSamples).coerceAtLeast(0.0), release)
                    if (attackElapsed[v] < fadeSamples) attackElapsed[v]++
                    // Part selection fixes gain before playback; no controller scanning or smoothing.
                    val ordinary = wet[v][i] * fade
                    value += ordinary
                    val profile = velocityProfiles[noteId]
                    val velocityGain = if (profile == null) velocityGains[noteId]
                        else changingVelocity(v, noteId, localTime, profile)
                    val delta = if (profile == null) gainDeltas[noteId] else note.partGain * velocityGain - 1.0
                    if (delta != 0.0) boostExtra += ordinary * delta
                    // Fade-weighted power count: transitions track existing note fades,
                    // while relative part boosts remain intact.
                    effectiveVoices += fade * fade
                    val d = shifters[v].chordDryFallback[i] * fade
                    if (abs(d) > abs(strongestDry)) strongestDry = d
                    if (dryDelta != null) {
                        val weighted = d * velocityGain
                        if (abs(weighted) > abs(strongestWeightedDry)) strongestWeightedDry = weighted
                    }
                }
                dry[i] = strongestDry * 32767.0
                if (dryDelta != null) dryDelta[i] = (strongestWeightedDry - strongestDry) * 32767.0
                // Equal-power chord normalization. Never boost a single voice or
                // a fading chord; the shared dry path is not normalized.
                if (effectiveVoices > 1.0) {
                    val normalization = sqrt(effectiveVoices)
                    value /= normalization
                    boostExtra /= normalization
                }
                // Fade the EQ with the existing fade-weighted voice count.
                // Single active voice is an exact bypass; keep filter history warm.
                val presence = (effectiveVoices - 1.0).coerceIn(0.0, 1.0)
                value = chordPresence.process(value, presence)
                if (levelReference != null) boostExtra = boostPresence.process(boostExtra, presence)
                // Keep the ordinary chord and boost increment separate until
                // the common dry path has been filtered and added.
                if (levelReference != null) {
                    levelReference[offset + i] = value
                    out[offset + i] = boostExtra
                } else out[offset + i] = value
            }
            if (lowHz.isFinite() && (filterActive || dryFilter.needsFadeOut())) {
                dryFilter.process(dry, segment, lowHz, highPassPercent)
            }
            if (dryDelta != null && dryDeltaFilter != null && lowHz.isFinite() &&
                (filterActive || dryDeltaFilter.needsFadeOut())) {
                dryDeltaFilter.process(dryDelta, segment, lowHz, highPassPercent)
            }
            for (i in 0 until segment) {
                val index = offset + i
                if (levelReference != null) {
                    // Preserve the full unboosted mix for RMS matching.
                    // Saturation belongs only at the final PCM output boundary.
                    val ordinary = levelReference[index] + dry[i]
                    levelReference[index] = ordinary
                    out[index] += ordinary
                    if (dryDelta != null) out[index] += dryDelta[i]
                } else out[index] += dry[i]
            }
            offset += segment
        }
        return out
    }
}

/** Complementary one-pole high shelf, nominal corner 1.5kHz at 48kHz.
 * Full strength reaches the configured gain at Nyquist. No allocations or lookahead. */
internal class ChordPresence(gainDb: Int = DEFAULT_DB) {
    companion object {
        const val DEFAULT_DB = 6
        const val MAX_DB = 12
    }
    private val pole = exp(-2.0 * PI * 1500.0 / 48000.0)
    private var low = 0.0
    private val lift = (Math.pow(10.0, gainDb.coerceIn(0, MAX_DB) / 20.0) - 1.0) * (1.0 + pole) / (2.0 * pole)
    fun process(sample: Double, amount: Double): Double {
        low += (1.0 - pole) * (sample - low)
        if (amount <= 0.0 || lift == 0.0) return sample
        return sample + (sample - low) * lift * amount
    }
}
