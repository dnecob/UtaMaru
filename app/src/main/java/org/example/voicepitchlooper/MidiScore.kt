package org.example.voicepitchlooper

import java.io.ByteArrayOutputStream

import java.util.ArrayDeque
import kotlin.math.pow
import kotlin.math.roundToLong

/** Absolute positions in the original 24 kHz MIDI timeline. B is exclusive. */
data class MidiLoop(val a: Long, val b: Long)
enum class MidiPreview { A, B }

/** Parsed SMF parts are indexed by track AND channel (format 0 also supports part selection). */
data class MidiPart(
    val id: Int, val track: Int, val channel: Int, val name: String, val count: Int,
    val velocityMean: Double, val originalRange: IntRange, val maxChord: Int,
    val bands: List<IntRange> = listOf(originalRange)
) {
    val caption: String get() = "Ch${channel + 1}  $name  (${count}音・${maxChord}和音)"
}

/** Whole-score bounds after the existing global MIDI octave setting. */
internal data class MidiPartPitchBounds(val part: MidiPart, val lowPitch: Int, val highPitch: Int) {
    val lowHz: Double get() = 440.0 * 2.0.pow((lowPitch - 69) / 12.0)
    val highHz: Double get() = 440.0 * 2.0.pow((highPitch - 69) / 12.0)
}

/** Precompiled, actually playable notes. For HOLD_LAST the end time already includes filled gaps. */
data class MidiVelocityChange(val offsetSample: Long, val velocity: Int)

data class MidiPlaybackNote(
    val id: Int, val pitch: Int, val startSample: Long, val endSample: Long,
    val partGain: Double = 1.0,
    // Original Note On velocity; zero is a Note Off, never a playable note.
    val velocity: Int = 127,
    // Gain-only changes inside one continuous synthesis voice, relative to startSample.
    val velocityChanges: List<MidiVelocityChange> = emptyList()
) {
    val hz: Double get() = 440.0 * 2.0.pow((pitch - 69) / 12.0)
    val label: String get() {
        val names = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
        return names[pitch % 12] + (pitch / 12 - 1)
    }
}

data class MidiNoteEdge(val sample: Long, val noteIndex: Int, val on: Boolean)
class MidiPlaybackPlan(
    val notes: List<MidiPlaybackNote>,
    val edges: List<MidiNoteEdge>,
    val lengthSamples: Long,
    val peakVoices: Int,
    val partCount: Int,
    val boostedParts: Set<Int> = emptySet(),
    val boostDb: Int = MidiScore.DEFAULT_BOOST_DB,
    val percussion: MidiPercussionPlan? = null
)

/** Source ranges in the original 24kHz MIDI timeline, in playback order. */
data class MidiPercussionSpan(val sourceStart: Long, val length: Long)
data class MidiPercussionTrack(val nativeMidi: ByteArray, val gain: Double)
data class MidiPercussionPlan(
    val sourceStart: Long, val sourceEnd: Long,
    val spans: List<MidiPercussionSpan>,
    val normalVelocityTracks: List<MidiPercussionTrack>,
    val fixedVelocityTracks: List<MidiPercussionTrack>
)

/** Entire parsing and rest-plan construction run before microphone capture starts. */
class MidiScore private constructor(
    val parts: List<MidiPart>,
    private val originalNotes: List<RawNote>,
    private val tempoChanges: List<Tempo>,
    private val meters: List<Meter>,
    private val programs: List<Program>,
    private val ppq: Int,
    private val endTick: Long,
    private val originalMidi: ByteArray,
    internal val partOctaves: Map<Int, Int> = emptyMap(),
    internal val bandMoves: Map<Int, List<Int>> = emptyMap(),
    internal val splitEnabled: Boolean = false
) {
    private fun shiftFor(id: Int, key: Int): Int {
        val moves = bandMoves[id] ?: return partOctaves[id] ?: 0
        val index = parts[id].bands.indexOfFirst { key in it }
        return moves.getOrNull(index) ?: 0
    }

    private val rawNotes = if (partOctaves.isEmpty() && bandMoves.isEmpty()) originalNotes else originalNotes.map { n ->
        val shift = shiftFor(n.partId, n.pitch)
        if (shift == 0) n else n.copy(pitch = n.pitch + 12 * shift)
    }

    // Pack from the bottom to determine the lowest feasible ceiling, preserving order.
    internal fun minimumCeiling(ids: Set<Int>, split: Boolean = false): Int =
        parts.filter { it.id in ids && it.channel != 9 }.maxOfOrNull { part ->
            var floor = 0
            for (range in if (split) part.bands else listOf(part.originalRange)) {
                val down = (range.first - floor) / 12
                floor = range.last - down * 12 + 1
            }
            floor - 1
        } ?: 0

    internal fun lowerToCeiling(ids: Set<Int>, ceiling: Int, split: Boolean = false): MidiScore {
        require(ceiling in minimumCeiling(ids, split)..127)
        val updated = partOctaves.toMutableMap()
        val moves = bandMoves.toMutableMap()
        for (part in parts) {
            if (part.id !in ids || part.channel == 9) continue
            val ranges = if (split) part.bands else listOf(part.originalRange)
            var top = ceiling
            // Shift higher ranges first. A lower range may not cross the one above it.
            val shifts = ranges.asReversed().map { range ->
                val down = ((range.last - top).coerceAtLeast(0) + 11) / 12
                top = range.first - 12 * down - 1
                -down
            }.asReversed()
            updated.remove(part.id)
            moves.remove(part.id)
            if (shifts.any { it != shifts.first() }) moves[part.id] = shifts
            else if (shifts.first() != 0) updated[part.id] = shifts.first()
        }
        return withPartOctaves(updated, moves, split)
    }

    internal fun bulkChoices(ids: Set<Int>) = octaveChoices(ids).filter { it <= 1 }

    internal fun octaveChoices(id: Int) = octaveChoices(setOf(id))

    internal fun octaveChoices(ids: Set<Int>): List<Int> {
        val ranges = parts.filter { it.id in ids && it.channel != 9 }.map { it.originalRange }
        if (ranges.isEmpty()) return listOf(0)
        return (3 downTo -3).filter { shift ->
            ranges.all { it.first + shift * 12 >= 0 && it.last + shift * 12 <= 127 }
        }
    }

    internal fun setOctaveFor(ids: Set<Int>, value: Int): MidiScore {
        require(value in octaveChoices(ids))
        val updated = partOctaves.toMutableMap()
        for (part in parts) if (part.id in ids && part.channel != 9) {
            if (value == 0) updated.remove(part.id) else updated[part.id] = value
        }
        return withPartOctaves(updated, bandMoves - ids, splitEnabled)
    }

    internal fun restoreOctaves(saved: MidiFileSettings?): MidiScore {
        if (saved == null) return this
        val values = saved.partOctaves.toMutableMap()
        // Fold the old global setting into previously selected pitched parts once.
        if (saved.shift != 0) for (part in parts) {
            if (part.channel == 9 || part.id !in saved.parts) continue
            val shift = (values[part.id] ?: 0) + saved.shift
            val range = part.originalRange
            if (range.first + 12 * shift >= 0) values[part.id] = shift
        }
        return withPartOctaves(values, saved.bandMoves, saved.splitEnabled)
    }

    internal fun withPartOctaves(values: Map<Int, Int>, moves: Map<Int, List<Int>> = emptyMap(),
                                 split: Boolean = false): MidiScore {
        if (values == partOctaves && moves == bandMoves && split == splitEnabled) return this
        val checked = moves.filter { (id, shifts) ->
            val part = parts.getOrNull(id) ?: return@filter false
            var prev = -1
            part.channel != 9 && id !in values && shifts.size == part.bands.size &&
                shifts.size > 1 && shifts.indices.all { index ->
                    val range = part.bands[index]
                    val shift = shifts[index]
                    val ok = shift in -10..0 && range.first + 12 * shift > prev
                    prev = range.last + 12 * shift
                    ok
                }
        }
        // Automatic limits may need more than three octaves.
        val valid = parts.filter { it.channel != 9 }.mapNotNull { part ->
            val shift = values[part.id] ?: return@mapNotNull null
            val r = part.originalRange
            if (shift in -10..3 && shift != 0 && r.first + 12 * shift >= 0 &&
                r.last + 12 * shift <= 127) part.id to shift else null
        }.toMap()
        return MidiScore(parts, originalNotes, tempoChanges, meters, programs, ppq, endTick,
            originalMidi, valid, checked, split)
    }

    private data class RawNote(val partId: Int, val pitch: Int, val start: Long, val end: Long, val velocity: Int)
    private data class Meter(val tick: Long, val beats: Int, val denominatorPower: Int)
    private data class Program(val track: Int, val channel: Int, val tick: Long, val value: Int)
    private data class Tempo(val tick: Long, val micros: Int, val ordinal: Int)
    private data class StampedNote(val pitch: Int, val start: Long, val end: Long, val velocity: Int)
    private data class Event(val tick: Long, val index: Int, val on: Boolean)
    private data class Interval(
        var id: Int, val pitch: Int, val start: Long, var end: Long,
        var writtenEnd: Long, var velocity: Int, var partGain: Double,
        var velocityPoints: List<Pair<Long, Int>> = emptyList()
    )

    /** Keep one voice for each connected strict overlap group, but calculate
     * the maximum velocity of only the notes active at each tick. Adjacent
     * non-overlapping notes still reattack. Part boost retains its existing
     * group-wide maximum; previews continue to use the original MIDI notes. */
    private fun mergeOverlappingPitches(intervals: List<Interval>): List<Interval> {
        val lastByPitch = HashMap<Int, Interval>()
        val merged = ArrayList<Interval>(intervals.size)
        val groupMembers = java.util.IdentityHashMap<Interval, MutableList<Interval>>()
        for (note in intervals.sortedWith(compareBy<Interval> { it.start }.thenBy { it.id })) {
            val last = lastByPitch[note.pitch]
            if (last != null && note.start < last.end) {
                val group = groupMembers.getOrPut(last) { arrayListOf(last.copy()) }
                group.add(note)
                last.end = maxOf(last.end, note.end)
                last.writtenEnd = maxOf(last.writtenEnd, note.writtenEnd)
                last.partGain = maxOf(last.partGain, note.partGain)
                last.id = minOf(last.id, note.id)
            } else {
                val group = note.copy()
                lastByPitch[note.pitch] = group
                merged.add(group)
            }
        }
        data class VelocityEdge(val tick: Long, val velocity: Int, val delta: Int)
        for ((group, notes) in groupMembers) {
            val edges = notes.flatMap { listOf(VelocityEdge(it.start, it.velocity, 1),
                VelocityEdge(it.end, it.velocity, -1)) }.sortedBy { it.tick }
            val active = java.util.TreeMap<Int, Int>()
            val points = ArrayList<Pair<Long, Int>>()
            var i = 0
            while (i < edges.size) {
                val tick = edges[i].tick
                while (i < edges.size && edges[i].tick == tick) {
                    val e = edges[i++]
                    val count = (active[e.velocity] ?: 0) + e.delta
                    if (count == 0) active.remove(e.velocity) else active[e.velocity] = count
                }
                if (active.isNotEmpty()) {
                    val velocity = active.lastKey()
                    if (points.lastOrNull()?.second != velocity) points.add(tick to velocity)
                }
            }
            group.velocity = points.first().second
            group.velocityPoints = points.drop(1)
        }
        return merged.sortedBy { it.id }
    }

    /** Whole score, selected pitched parts only; independent of AB range and rests. */
    internal fun selectedPartPitchBounds(selected: Set<Int>, octaveShift: Int): List<MidiPartPitchBounds> {
        val pitched = parts.filter { it.id in selected && it.channel != 9 }
        val bounds = pitched.associate { it.id to (Int.MAX_VALUE to Int.MIN_VALUE) }.toMutableMap()
        for (note in rawNotes) {
            val previous = bounds[note.partId] ?: continue
            if (note.end > note.start) bounds[note.partId] =
                minOf(previous.first, note.pitch) to maxOf(previous.second, note.pitch)
        }
        return pitched.mapNotNull { part ->
            val (low, high) = bounds.getValue(part.id)
            if (low > high) null else MidiPartPitchBounds(part, low + octaveShift * 12, high + octaveShift * 12)
        }
    }

    internal fun selectedPitchBounds(selected: Set<Int>, octaveShift: Int,
                                     partOctavesDown: Map<Int, Int> = emptyMap()): Pair<Double, Double>? {
        val bounds = selectedPartPitchBounds(selected, octaveShift)
        if (bounds.isEmpty()) return null
        return bounds.minOf { it.lowHz / 2.0.pow(partOctavesDown[it.part.id] ?: 0) } to
            bounds.maxOf { it.highHz / 2.0.pow(partOctavesDown[it.part.id] ?: 0) }
    }

    /** Highest transposed note of each selected pitched part over the whole score. */
    internal fun selectedPartHighNotes(selected: Set<Int>, octaveShift: Int): List<Pair<MidiPart, MidiPlaybackNote>> =
        selectedPartPitchBounds(selected, octaveShift).map {
            it.part to MidiPlaybackNote(0, it.highPitch, 0L, 0L)
        }

    /** Build a completed timeline with automatically sized polyphony, including rest handling and optional time-range clipping, exactly once. */
    fun prepare(selected: Set<Int>, restMode: RestPlaybackMode = RestPlaybackMode.HOLD_LAST,
                octaveShift: Int = 0,
                boostedParts: Set<Int> = emptySet(),
                loop: MidiLoop? = null,
                boostDb: Int = DEFAULT_BOOST_DB,
                partOctavesDown: Map<Int, Int> = emptyMap()): MidiPlaybackPlan {
        require(octaveShift in -2..2) { "オクターブ移調は-2〜+2の範囲で指定してください" }
        require(selected.isNotEmpty()) { "MIDIのパートを選択してください" }
        require(selected.all { id -> parts.any { it.id == id } }) { "MIDIのパート指定が不正です" }
        require(selected.containsAll(boostedParts)) { "ブースト対象は選択済みパートに限ります" }
        require(boostDb in MIN_BOOST_DB..MAX_BOOST_DB) { "Invalid MIDI part boost" }
        val boostGain = 10.0.pow(boostDb / 20.0)
        val pitched = parts.filter { it.id in selected && it.channel != 9 }.mapTo(hashSetOf()) { it.id }
        require(pitched.isNotEmpty()) { "音程変換するパートを1つ以上選択してください" }
        // Temporary per-part transposition must precede duplicate-pitch merging.
        // Part IDs distinguish tracks even when they share a MIDI channel.
        require(partOctavesDown.keys.all { it in pitched })
        require(partOctavesDown.values.all { it in 0..(octaveShift + 2) })
        if (partOctavesDown.isNotEmpty()) {
            require(selectedPartPitchBounds(selected, octaveShift).all {
                it.lowPitch - 12 * (partOctavesDown[it.part.id] ?: 0) >= 0 && it.highPitch <= 127
            })
        }
        val drums = selected - pitched
        val chosen = rawNotes.filter { it.partId in pitched }
        require(chosen.isNotEmpty()) { "選択したパートに音符がありません" }

        // Compare note endings at original MIDI ticks, never at rounded PCM samples.
        // A one-tick stagger must NOT be mistaken for a simultaneous ending.
        val events = ArrayList<Event>(chosen.size * 2)
        chosen.forEachIndexed { index, n ->
            if (n.end > n.start) {
                events.add(Event(n.start, index, true))
                events.add(Event(n.end, index, false))
            }
        }
        events.sortWith(compareBy<Event> { it.tick }.thenBy { if (it.on) 1 else 0 }.thenBy { it.index })
        require(events.isNotEmpty()) { "長さのあるMIDI音符がありません" }
        val lastTick = maxOf(endTick, events.last().tick)

        // Tick spans are first resolved without a tempo approximation. The active
        // set only contains selected parts, so a rest is 'ALL selected parts rest'.
        data class Span(val begin: Long, val end: Long, val ids: IntArray, val isGap: Boolean)
        val spans = ArrayList<Span>()
        val active = linkedSetOf<Int>()
        // Preserve the original MIDI origin; leading silence is only trimmed in part audition.
        var prev = 0L
        var at = 0
        while (at < events.size) {
            val tick = events[at].tick
            if (tick > prev) spans.add(Span(prev, tick, active.toIntArray(), active.isEmpty()))
            val ended = ArrayList<Int>(4)
            // All same-tick note-offs are a single ending, even if different parts.
            while (at < events.size && events[at].tick == tick && !events[at].on) {
                if (active.remove(events[at].index)) ended.add(events[at].index)
                at++
            }
            while (at < events.size && events[at].tick == tick && events[at].on) {
                active.add(events[at].index)
                at++
            }
            // No newly-active notes: only the last notes ending at THIS tick may
            // fill the following all-rest span, not earlier-ended notes.
            if (active.isEmpty() && ended.isNotEmpty()) {
                // Store a tiny marker span (zero duration) for the exact ending group.
                spans.add(Span(tick, tick, ended.toIntArray(), true))
            }
            prev = tick
        }
        if (lastTick > prev) spans.add(Span(prev, lastTick, active.toIntArray(), active.isEmpty()))

        // Convert the event stream into playback intervals. A HOLD fill always
        // extends ONLY the group ending at the same exact tick, and only while
        // there are no real selected notes. No per-part filling is performed.
        val extendedEnd = LongArray(chosen.size) { chosen[it].end }
        var held = IntArray(0)
        for (s in spans) {
            if (s.begin == s.end) {
                if (s.isGap) held = s.ids
                continue
            }
            if (!s.isGap) { held = IntArray(0); continue }
            if (restMode.holdsPreviousPitch && held.isNotEmpty()) {
                for (idx in held) {
                    val n = chosen[idx]
                    if (n.end <= s.begin) {
                        extendedEnd[idx] = maxOf(extendedEnd[idx], s.end)
                    }
                }
            }
        }
        val intervals = ArrayList<Interval>(chosen.size)
        chosen.forEachIndexed { i, n ->
            if (n.end > n.start) intervals.add(Interval(i, n.pitch - 12 * (partOctavesDown[n.partId] ?: 0), n.start,
                if (restMode.holdsPreviousPitch) extendedEnd[i] else n.end,
                n.end, n.velocity, if (n.partId in boostedParts) boostGain else 1.0))
        }
        val merged = mergeOverlappingPitches(intervals)

        // Global tempo map, including non-selected tracks, resolved off the audio thread.
        val ticks = (merged.flatMap { listOf(it.start, it.end, it.writtenEnd) + it.velocityPoints.map { point -> point.first } } + lastTick).distinct().sorted()
        val timeAtTick = HashMap<Long, Long>(ticks.size)
        val changes = tempoChanges.sortedWith(compareBy<Tempo> { it.tick }.thenBy { it.ordinal })
        var changeIndex = 0
        var tempo = 500_000
        var cursor = 0L
        var numerator = 0L
        for (tick in ticks) {
            while (changeIndex < changes.size && changes[changeIndex].tick <= tick) {
                val change = changes[changeIndex++]
                numerator += (change.tick - cursor) * tempo
                cursor = change.tick
                tempo = change.micros
            }
            val microTimesPpq = numerator + (tick - cursor) * tempo
            timeAtTick[tick] = (microTimesPpq.toDouble() * 24_000.0 /
                (ppq * 1_000_000.0)).roundToLong()
        }
        // Transpose the precompiled playback notes only; MIDI timing, parts and
        // exact-tick HOLD_LAST groups remain unchanged. No per-frame shift work.
        val mapped = merged.mapIndexedNotNull { index, it ->
            val begin = timeAtTick.getValue(it.start)
            val end = timeAtTick.getValue(it.end)
            if (end <= begin) null else {
                val pitch = it.pitch + octaveShift * 12
                require(pitch in 0..127) {
                    "移調後のMIDI音程が0〜127の範囲外です。オクターブ設定を変更してください"
                }
                // Several ticks can round to one PCM sample. Last change at that
                // sample wins; a change at the exclusive end has no audible duration.
                val points = linkedMapOf(0L to it.velocity)
                for ((tick, velocity) in it.velocityPoints) {
                    val offset = timeAtTick.getValue(tick) - begin
                    if (offset < end - begin) points[offset] = velocity
                }
                var previous = points.getValue(0L)
                val changes = ArrayList<MidiVelocityChange>()
                for ((offset, velocity) in points) if (offset > 0 && velocity != previous) {
                    changes.add(MidiVelocityChange(offset, velocity))
                    previous = velocity
                }
                MidiPlaybackNote(index, pitch, begin, end, it.partGain, points.getValue(0L), changes)
            }
        }
        require(mapped.isNotEmpty()) { "長さのあるMIDI音符がありません" }

        val range = sampleRange(loop)
        val clipped = mapped.mapNotNull { n ->
            val begin = maxOf(n.startSample, range.first)
            val end = minOf(n.endSample, range.second)
            if (end > begin) {
                val offset = begin - n.startSample
                val velocity = n.velocityChanges.lastOrNull { it.offsetSample <= offset }?.velocity ?: n.velocity
                val changes = n.velocityChanges.filter { it.offsetSample > offset && it.offsetSample < end - n.startSample }
                    .map { it.copy(offsetSample = it.offsetSample - offset) }
                n.copy(startSample = begin - range.first, endSample = end - range.first,
                    velocity = velocity, velocityChanges = changes)
            } else null
        }
        // Clip in original MIDI coordinates first: saved A/B positions and native
        // previews always refer to written time. Only the live SKIP plan removes
        // the complement of the union of selected note intervals, including
        // leading/trailing rests. Overlapping notes retain their relative timing.
        var length = range.second - range.first
        val playback = if (restMode == RestPlaybackMode.SKIP_TO_NEXT && clipped.isNotEmpty()) {
            val offsets = LongArray(clipped.size)
            var coveredEnd = 0L
            var removed = 0L
            for (i in clipped.indices.sortedBy { clipped[it].startSample }) {
                val n = clipped[i]
                if (n.startSample > coveredEnd) removed += n.startSample - coveredEnd
                offsets[i] = removed
                coveredEnd = maxOf(coveredEnd, n.endSample)
            }
            length = coveredEnd - removed
            clipped.mapIndexed { i, n ->
                n.copy(startSample = n.startSample - offsets[i], endSample = n.endSample - offsets[i])
            }
        } else clipped
        val resultEdges = ArrayList<MidiNoteEdge>(playback.size * 2)
        playback.forEachIndexed { i, n ->
            resultEdges.add(MidiNoteEdge(n.startSample, i, true))
            resultEdges.add(MidiNoteEdge(n.endSample, i, false))
        }
        resultEdges.sortWith(compareBy<MidiNoteEdge> { it.sample }
            .thenBy { if (it.on) 1 else 0 }.thenBy { it.noteIndex })
        var activeCount = 0
        var peak = 0
        for (edge in resultEdges) {
            activeCount += if (edge.on) 1 else -1
            peak = maxOf(peak, activeCount)
        }
        require(peak > 0) { "指定範囲に再生可能なMIDI音符がありません" }
        // The drum stream never participates in pitch, HOLD, SKIP or peak-voice calculations.
        // Map the compacted score clock back to the original MIDI clock without re-timing drums.
        val percussion = if (drums.isEmpty()) null else {
            val spans = ArrayList<MidiPercussionSpan>()
            if (restMode == RestPlaybackMode.SKIP_TO_NEXT) {
                for (note in clipped.sortedBy { it.startSample }) {
                    val start = range.first + note.startSample
                    val end = range.first + note.endSample
                    val last = spans.lastOrNull()
                    if (last != null && start <= last.sourceStart + last.length) {
                        spans[spans.lastIndex] = last.copy(length = maxOf(last.length, end - last.sourceStart))
                    } else spans.add(MidiPercussionSpan(start, end - start))
                }
            } else spans.add(MidiPercussionSpan(range.first, length))
            check(spans.sumOf { it.length } == length)
            // Render boosted and unboosted drums separately so gain is applied in PCM,
            // not approximated by changing MIDI velocity or clipping the synth's samples.
            fun tracks(useVelocity: Boolean): List<MidiPercussionTrack> = listOf(
                (drums - boostedParts) to 1.0, (drums intersect boostedParts) to boostGain
            ).mapNotNull { (ids, gain) ->
                if (ids.isEmpty()) null else preparePercussionNativeMidi(ids, range.second, useVelocity)
                    ?.let { MidiPercussionTrack(it, gain) }
            }
            MidiPercussionPlan(range.first, range.second, spans, tracks(true), tracks(false))
        }
        return MidiPlaybackPlan(playback, resultEdges, length.coerceAtLeast(1L), peak, selected.size,
            boostedParts.toSet(), boostDb, percussion)
    }

    private data class BarSegment(val start: Long, val end: Long, val unitNumerator: Long,
                                  val unitDenominator: Long, val firstBar: Long, val count: Long)

    private val barSegments: List<BarSegment> by lazy {
        val changes = (listOf(Meter(0L, 4, 2)) + meters).sortedBy { it.tick }
            .groupBy { it.tick }.values.map { it.last() }.filter { it.tick < endTick }
        var first = 1L
        changes.mapIndexed { i, m ->
            val end = changes.getOrNull(i + 1)?.tick ?: endTick
            val num = ppq.toLong() * 4L * m.beats
            val den = 1L shl m.denominatorPower
            // A mid-measure signature change starts a new measure, closing the partial one.
            val count = ((end - m.tick) * den + num - 1) / num
            BarSegment(m.tick, end, num, den, first, count).also { first += count }
        }
    }

    val measureCount: Int get() = barSegments.sumOf { it.count }.coerceIn(1L, Int.MAX_VALUE.toLong() - 1).toInt()

    private fun measureStart(bar: Int): Long {
        require(bar in 1..measureCount + 1)
        if (bar == measureCount + 1) return endTick
        val s = barSegments.last { it.firstBar <= bar.toLong() }
        val n = bar.toLong() - s.firstBar
        return (s.start + (n * s.unitNumerator + s.unitDenominator / 2) / s.unitDenominator).coerceAtMost(s.end)
    }

    private val sortedTempos by lazy { tempoChanges.sortedWith(compareBy<Tempo> { it.tick }.thenBy { it.ordinal }) }
    private fun samplesAtTicks(ticks: Collection<Long>): Map<Long, Long> {
        var i = 0; var cursor = 0L; var tempo = 500_000; var numerator = 0L
        return ticks.distinct().sorted().associateWith { tick ->
            while (i < sortedTempos.size && sortedTempos[i].tick <= tick) {
                val c = sortedTempos[i++]
                numerator += (c.tick - cursor) * tempo
                cursor = c.tick; tempo = c.micros
            }
            ((numerator + (tick - cursor) * tempo).toDouble() * 24_000.0 /
                (ppq * 1_000_000.0)).roundToLong()
        }
    }

    val durationSamples: Long by lazy { samplesAtTicks(listOf(endTick)).getValue(endTick) }

    /** Migrate a previously saved inclusive bar range, without changing its timing. */
    internal fun legacyBarLoop(a: Int, b: Int): MidiLoop? {
        if (a !in 1..measureCount || b !in a..measureCount) return null
        val start = measureStart(a); val end = measureStart(b + 1)
        val map = samplesAtTicks(listOf(start, end))
        val first = map.getValue(start); val last = map.getValue(end)
        return if (last > first) MidiLoop(first, last) else null
    }

    /** Real note boundaries of all selected parts, before any rest filling. */
    internal fun selectedNoteRange(selected: Set<Int>): MidiLoop? {
        val pitched = parts.filter { it.channel != 9 && it.id in selected }.mapTo(hashSetOf()) { it.id }
        val notes = rawNotes.filter { it.partId in pitched && it.end > it.start }
        if (notes.isEmpty()) return null
        val start = notes.minOf { it.start }; val end = notes.maxOf { it.end }
        val map = samplesAtTicks(listOf(start, end))
        val first = map.getValue(start); val last = map.getValue(end)
        return if (last > first) MidiLoop(first, last) else null
    }

    fun sampleRange(loop: MidiLoop?): Pair<Long, Long> {
        val a = loop?.a ?: 0L
        val b = loop?.b ?: durationSamples
        require(a >= 0 && b > a && b <= durationSamples) { "Invalid MIDI time range" }
        return a to b
    }

    /** Both the SMF renderer and the UI use this same original-time mapping. */
    internal fun previewTimeline(loop: MidiLoop?, preview: MidiPreview,
                                 seekPosition: Long? = null, wrapAfterSeek: Boolean = true): MidiPreviewTimeline {
        val (a, b) = sampleRange(loop)
        val start = seekPosition?.coerceIn(a, b - minOf(24L, b - a))
        val ranges = if (start != null) {
            if (preview == MidiPreview.B && wrapAfterSeek) listOf(start to b, a to b)
            else listOf(start to b)
        } else when (preview) {
            // Audition only the selected A/B interval. B auditions the seam once,
            // then plays one complete A-to-B pass without entering the rest of the song.
            MidiPreview.A -> listOf(a to b)
            MidiPreview.B -> listOf(maxOf(a, b - 120_000L) to b, a to b)
        }
        return MidiPreviewTimeline(ranges)
    }

    /** Selected-only preview, rendered as a fresh SMF on a millisecond time grid.
     * Clip notes at every preview boundary, including notes already sounding at A.
     * Program changes are retained per part; no volume/expression automation.
     * Fixed-velocity audition uses 100, just like the solo preview.
     */
    fun prepareSelectedNativeMidi(selected: Set<Int>, shift: Int, loop: MidiLoop?, preview: MidiPreview,
                                  useVelocity: Boolean = true, seekPosition: Long? = null,
                                  wrapAfterSeek: Boolean = true): ByteArray {
        require(selected.all { id -> parts.any { it.id == id } } &&
            parts.any { it.id in selected && it.channel != 9 })
        val ranges = previewTimeline(loop, preview, seekPosition, wrapAfterSeek).ranges
        val notes = rawNotes.filter { it.partId in selected && it.end > it.start }
        val selectedParts = parts.filter { it.id in selected }
        val selectedPrograms = programs.filter { pr -> selectedParts.any { it.track == pr.track && it.channel == pr.channel } }
        val times = samplesAtTicks(notes.flatMap { listOf(it.start, it.end) } + selectedPrograms.map { it.tick })
        val out = ByteArrayOutputStream()
        out.write("MThd".toByteArray(Charsets.US_ASCII)); writeInt32(out, 6)
        writeInt16(out, 1); writeInt16(out, selectedParts.size + 1); writeInt16(out, 500)
        fun track(data: ByteArray) { out.write("MTrk".toByteArray(Charsets.US_ASCII)); writeInt32(out, data.size); out.write(data) }
        // One tick = 1ms; use original resolved tempo timings, not a constant song tempo.
        track(byteArrayOf(0, 0xff.toByte(), 0x51, 3, 7, 0xa1.toByte(), 0x20, 0, 0xff.toByte(), 0x2f, 0))
        val available = (0..15).filter { it != 9 }.toMutableList()
        data class Msg(val tick: Long, val order: Int, val bytes: ByteArray)
        fun ms(sample: Long) = (sample + 12) / 24
        for (part in selectedParts) {
            val ch = if (part.channel == 9) 9 else if (available.remove(part.channel)) part.channel
                else if (available.isNotEmpty()) available.removeAt(0) else part.channel
            val pr = selectedPrograms.filter { it.track == part.track && it.channel == part.channel }.sortedBy { it.tick }
            val pn = notes.filter { it.partId == part.id }
            val messages = ArrayList<Msg>()
            var base = 0L
            for ((from, to) in ranges) {
                val initial = pr.lastOrNull { times.getValue(it.tick) <= from }?.value ?: 0
                messages.add(Msg(ms(base), 1, byteArrayOf((0xc0 or ch).toByte(), initial.toByte())))
                for (program in pr) {
                    val t = times.getValue(program.tick)
                    if (t > from && t < to) messages.add(Msg(ms(base + t - from), 1,
                        byteArrayOf((0xc0 or ch).toByte(), program.value.toByte())))
                }
                for (n in pn) {
                    val start = maxOf(from, times.getValue(n.start)); val end = minOf(to, times.getValue(n.end))
                    if (end <= start) continue
                    val pitch = if (part.channel == 9) n.pitch else n.pitch + shift * 12
                    require(pitch in 0..127) { "移調後のMIDI音程が0〜127の範囲外です。オクターブ設定を変更してください" }
                    val on = ms(base + start - from); val off = ms(base + end - from)
                    if (off <= on) continue
                    val velocity = if (useVelocity) n.velocity else 100
                    messages.add(Msg(on, 2, byteArrayOf((0x90 or ch).toByte(), pitch.toByte(), velocity.toByte())))
                    messages.add(Msg(off, 0, byteArrayOf((0x80 or ch).toByte(), pitch.toByte(), 0)))
                }
                base += to - from
            }
            val data = ByteArrayOutputStream(); var last = 0L
            for (m in messages.sortedWith(compareBy<Msg> { it.tick }.thenBy { it.order })) {
                writeVlq(data, m.tick - last); data.write(m.bytes); last = m.tick
            }
            writeVlq(data, ms(base) - last); data.write(byteArrayOf(0xff.toByte(), 0x2f, 0)); track(data.toByteArray())
        }
        return out.toByteArray()
    }

    /** Native GM channel 10 only, with the same resolved tempo map as the pitch plan.
     * No leading trim, rest filling, pitch transpose or per-event time accumulation.
     * Use the same 1 ms SMF grid as native A/B preview (rounding at absolute times).
     * Drums before A are retained so that tails at A are not retriggered. */
    private fun preparePercussionNativeMidi(ids: Set<Int>, endSample: Long,
                                            useVelocity: Boolean): ByteArray? {
        val notes = rawNotes.filter { it.partId in ids && it.end > it.start }
        if (notes.isEmpty()) return null
        val selectedParts = parts.filter { it.id in ids }
        val kitPrograms = programs.filter { pr -> selectedParts.any { it.track == pr.track && it.channel == pr.channel } }
        val times = samplesAtTicks(notes.flatMap { listOf(it.start, it.end) } + kitPrograms.map { it.tick })
        data class Msg(val tick: Long, val order: Int, val bytes: ByteArray)
        fun ms(sample: Long) = (sample + 12L) / 24L
        val endMs = ms(endSample)
        val messages = ArrayList<Msg>()
        for (note in notes) {
            val start = times.getValue(note.start)
            val end = minOf(times.getValue(note.end), endSample)
            if (start >= end) continue
            val on = ms(start)
            // Retain even an extremely short valid percussion event on the native grid.
            if (on >= endMs) continue
            val off = maxOf(on + 1L, ms(end)).coerceAtMost(endMs)
            messages.add(Msg(on, 2, byteArrayOf(0x99.toByte(), note.pitch.toByte(),
                (if (useVelocity) note.velocity else 100).toByte())))
            messages.add(Msg(off, 0, byteArrayOf(0x89.toByte(), note.pitch.toByte(), 0)))
        }
        if (messages.isEmpty()) return null
        for (program in kitPrograms) {
            val tick = ms(times.getValue(program.tick))
            if (tick < endMs) messages.add(Msg(tick, 1, byteArrayOf(0xc9.toByte(), program.value.toByte())))
        }
        val data = ByteArrayOutputStream()
        // 500 PPQ at 120 BPM = 1 ms/tick. GM drum channel and program changes; no vendor SysEx.
        data.write(byteArrayOf(0, 0xff.toByte(), 0x51, 3, 7, 0xa1.toByte(), 0x20))
        var last = 0L
        for (msg in messages.sortedWith(compareBy<Msg> { it.tick }.thenBy { it.order })) {
            writeVlq(data, msg.tick - last)
            data.write(msg.bytes)
            last = msg.tick
        }
        writeVlq(data, endMs - last)
        data.write(byteArrayOf(0xff.toByte(), 0x2f, 0))
        val out = ByteArrayOutputStream()
        out.write("MThd".toByteArray(Charsets.US_ASCII)); writeInt32(out, 6)
        writeInt16(out, 0); writeInt16(out, 1); writeInt16(out, 500)
        out.write("MTrk".toByteArray(Charsets.US_ASCII)); writeInt32(out, data.size()); data.writeTo(out)
        return out.toByteArray()
    }

    /** Raw part audition: trim only the opening silence. Preserve interior rests,
     * note lengths, overlaps and global tempo changes. Do not use HOLD_LAST. */
    fun preparePartPreview(partId: Int): List<MidiPlaybackNote> {
        require(parts.any { it.id == partId }) { "MIDIパートが見つかりません" }
        val selectedNotes = rawNotes.filter { it.partId == partId && it.end > it.start }
        require(selectedNotes.isNotEmpty()) { "試聴できる音符がありません" }
        val firstTick = selectedNotes.minOf { it.start }
        val ticks = (selectedNotes.flatMap { listOf(it.start, it.end) } + firstTick)
            .distinct().sorted()
        val timeAtTick = HashMap<Long, Long>(ticks.size)
        val changes = tempoChanges.sortedWith(compareBy<Tempo> { it.tick }.thenBy { it.ordinal })
        var ci = 0
        var tempo = 500_000
        var cursor = 0L
        var numerator = 0L
        for (tick in ticks) {
            while (ci < changes.size && changes[ci].tick <= tick) {
                val change = changes[ci++]
                numerator += (change.tick - cursor) * tempo
                cursor = change.tick
                tempo = change.micros
            }
            timeAtTick[tick] = ((numerator + (tick - cursor) * tempo).toDouble() * 24_000.0 /
                (ppq * 1_000_000.0)).roundToLong()
        }
        val leadingSamples = timeAtTick.getValue(firstTick)
        return selectedNotes.mapIndexedNotNull { i, note ->
            val start = timeAtTick.getValue(note.start) - leadingSamples
            val end = timeAtTick.getValue(note.end) - leadingSamples
            if (end > start) MidiPlaybackNote(i, note.pitch, start, end, velocity = note.velocity) else null
        }.sortedBy { it.startSample }
    }

    /** Native Android MIDI audition: preserve the selected track/channel's program
     * changes, sustain, pitch bends and percussion channel. Ignore MIDI volume,
     * expression automation; preserve original note-on velocity unless disabled
     * for audition only (then use the legacy fixed velocity of 100).
     * Shift its first actual Note On to tick zero; tempo changes remain aligned.
     * Unsupported vendor banks/SysEx are deliberately not forwarded: use GM sounds.
     */
    fun preparePartNativeMidi(partId: Int, useVelocity: Boolean = true): ByteArray {
        val part = parts.firstOrNull { it.id == partId }
            ?: throw IllegalArgumentException("MIDIパートが見つかりません")
        val firstTick = rawNotes.asSequence().filter { it.partId == partId && it.end > it.start }
            .map { it.start }.minOrNull()
            ?: throw IllegalArgumentException("試聴できる音符がありません")

        data class Message(val tick: Long, val ordinal: Int, val data: ByteArray)
        val tempos = ArrayList<Message>()
        val channelEvents = ArrayList<Message>()
        val rd = Reader(originalMidi)
        require(rd.tag() == "MThd")
        val headerSize = rd.u32()
        rd.skip(2) // MIDI format
        val tracks = rd.u16()
        rd.skip(headerSize - 4)
        var ordinal = 0
        for (trackIndex in 0 until tracks) {
            require(rd.tag() == "MTrk")
            val size = rd.u32()
            val limit = rd.pos + size
            var tick = 0L
            var runningStatus = -1
            while (rd.pos < limit) {
                tick += rd.vlq(limit)
                val first = rd.peek(limit)
                val status = if (first and 0x80 != 0) {
                    val value = rd.u8(limit)
                    if (value < 0xf0) runningStatus = value else runningStatus = -1
                    value
                } else runningStatus
                when (status) {
                    0xff -> {
                        val meta = rd.u8(limit)
                        val len = rd.vlq(limit).toInt()
                        val payload = ByteArray(len) { rd.u8(limit).toByte() }
                        if (meta == 0x51 && len == 3) {
                            val event = byteArrayOf(0xff.toByte(), 0x51, 0x03) + payload
                            tempos.add(Message(tick, ordinal++, event))
                        }
                    }
                    0xf0, 0xf7 -> {
                        val len = rd.vlq(limit).toInt()
                        rd.skip(len) // Vendor SysEx: not guaranteed in Android's GM synth.
                    }
                    in 0x80..0xef -> {
                        val command = status and 0xf0
                        val channel = status and 15
                        val a = rd.u8(limit)
                        val b = if (command in 0xc0..0xd0) -1 else rd.u8(limit)
                        if (trackIndex == part.track && channel == part.channel) {
                            // Volume/expression (including fine resolution) are not auditioned.
                            if (command == 0xb0 && a in listOf(7, 11, 39, 43)) continue
                            val bytes = if (b < 0) byteArrayOf(status.toByte(), a.toByte())
                                else byteArrayOf(status.toByte(), a.toByte(), b.toByte())
                            // Solo preview reads original MIDI events, including running status.
                            if (command == 0x80 || command == 0x90 || command == 0xa0) {
                                val key = a + 12 * shiftFor(partId, a)
                                if (key !in 0..127) continue
                                bytes[1] = key.toByte()
                            }
                            // Force standard GM bank 0 instead of vendor-specific GS/XG banks.
                            if (command == 0xb0 && a in listOf(0, 32)) bytes[2] = 0
                            // A zero-velocity Note On is a Note Off, even in fixed-velocity mode.
                            if (!useVelocity && command == 0x90 && b > 0) bytes[2] = 100.toByte()
                            if (command == 0x80) bytes[2] = 0
                            val isNote = command == 0x90 || command == 0x80
                            if (tick >= firstTick || !isNote) {
                                channelEvents.add(Message(maxOf(0L, tick - firstTick), ordinal++, bytes))
                            }
                        }
                    }
                    else -> throw IllegalArgumentException("MIDIイベントが不正です")
                }
            }
            require(rd.pos == limit)
        }
        // Preserve effective tempo at the trimmed beginning, not the tempo at tick 0.
        val sortedTempos = tempos.sortedWith(compareBy<Message> { it.tick }.thenBy { it.ordinal })
        val preTempo = sortedTempos.lastOrNull { it.tick <= firstTick }
        val soloTempo = ArrayList<Message>()
        if (preTempo != null) soloTempo.add(Message(0L, 0, preTempo.data))
        for (t in sortedTempos) if (t.tick > firstTick)
            soloTempo.add(Message(t.tick - firstTick, t.ordinal, t.data))

        fun encodeTrack(events: List<Message>): ByteArray {
            val result = ByteArrayOutputStream()
            var prevTick = 0L
            for (e in events.sortedWith(compareBy<Message> { it.tick }.thenBy { it.ordinal })) {
                require(e.tick >= prevTick)
                writeVlq(result, e.tick - prevTick)
                result.write(e.data)
                prevTick = e.tick
            }
            result.write(byteArrayOf(0, 0xff.toByte(), 0x2f, 0))
            return result.toByteArray()
        }
        val out = ByteArrayOutputStream()
        out.write("MThd".toByteArray(Charsets.US_ASCII))
        writeInt32(out, 6)
        writeInt16(out, 1) // format 1: tempo track + the selected channel
        writeInt16(out, 2)
        writeInt16(out, ppq)
        for (events in listOf(soloTempo, channelEvents)) {
            val data = encodeTrack(events)
            out.write("MTrk".toByteArray(Charsets.US_ASCII))
            writeInt32(out, data.size)
            out.write(data)
        }
        return out.toByteArray()
    }

    private fun writeInt16(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 8) and 255)
        out.write(value and 255)
    }

    private fun writeInt32(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 255)
        out.write((value ushr 16) and 255)
        out.write((value ushr 8) and 255)
        out.write(value and 255)
    }

    private fun writeVlq(out: ByteArrayOutputStream, value: Long) {
        require(value in 0L..0x0fffffffL)
        var shift = 21
        while (shift > 0 && value < (1L shl shift)) shift -= 7
        while (shift > 0) {
            out.write((((value ushr shift) and 127L) or 128L).toInt())
            shift -= 7
        }
        out.write((value and 127L).toInt())
    }

    companion object {
        internal fun keyLabel(key: Int): String {
            require(key in 0..127)
            return arrayOf("C","C#","D","D#","E","F","F#","G","G#","A","A#","B")[key % 12] + (key / 12 - 1)
        }

        const val MIN_BOOST_DB = 1
        const val MAX_BOOST_DB = 10
        const val DEFAULT_BOOST_DB = 3

        private const val MAX_FILE_BYTES = 8 * 1024 * 1024
        private const val MAX_NOTES = 100_000

        /** Maximum simultaneous distinct pitches in the original part.
         * Evaluate only after all edges at a tick, so adjacent notes never overlap. */
        private fun maxChord(notes: List<StampedNote>): Int {
            data class PitchEdge(val tick: Long, val pitch: Int, val delta: Int)
            val edges = ArrayList<PitchEdge>(notes.size * 2)
            for (note in notes) {
                if (note.end <= note.start) continue
                edges.add(PitchEdge(note.start, note.pitch, 1))
                edges.add(PitchEdge(note.end, note.pitch, -1))
            }
            edges.sortBy { it.tick }
            val active = HashMap<Int, Int>()
            var peak = 0
            var i = 0
            while (i < edges.size) {
                val tick = edges[i].tick
                while (i < edges.size && edges[i].tick == tick) {
                    val edge = edges[i++]
                    val count = (active[edge.pitch] ?: 0) + edge.delta
                    if (count == 0) active.remove(edge.pitch) else active[edge.pitch] = count
                }
                peak = maxOf(peak, active.size)
            }
            return peak
        }

        // Track names in older Japanese SMFs commonly use Windows-31J.
        // Reject malformed UTF-8 before replacement characters hide the original bytes.
        private fun decodeTrackName(bytes: ByteArray, start: Int, length: Int): String {
            fun decode(charset: java.nio.charset.Charset): String? = try {
                charset.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes, start, length)).toString()
            } catch (_: java.nio.charset.CharacterCodingException) {
                null
            }
            val text = decode(Charsets.UTF_8)
                ?: runCatching { java.nio.charset.Charset.forName("windows-31j") }.getOrNull()?.let { decode(it) }
                ?: runCatching { java.nio.charset.Charset.forName("Shift_JIS") }.getOrNull()?.let { decode(it) }
                ?: String(bytes, start, length, Charsets.UTF_8)
            return text.removePrefix("\uFEFF").trimEnd('\u0000').take(48)
                .dropLastWhile { it.isHighSurrogate() }
        }

        fun parse(bytes: ByteArray): MidiScore {
            require(bytes.size in 14..MAX_FILE_BYTES) { "MIDIファイルは8MB以内にしてください" }
            val rd = Reader(bytes)
            require(rd.tag() == "MThd") { "標準MIDIファイル(.mid)ではありません" }
            val headerLength = rd.u32()
            require(headerLength in 6..1024 && headerLength <= rd.remaining()) { "MIDIヘッダーが不正です" }
            val format = rd.u16()
            require(format in 0..1) { "MIDI形式0・1のみ対応しています（形式2は非対応）" }
            val trackCount = rd.u16()
            require(trackCount in 1..128) { "MIDIトラック数が不正です" }
            val division = rd.u16()
            require(division in 1..0x7fff) { "SMPTE時間形式のMIDIは非対応です" }
            rd.skip(headerLength - 6)
            val tempParts = linkedMapOf<Pair<Int, Int>, MutableList<StampedNote>>()
            val names = mutableMapOf<Int, String>()
            val tempo = mutableListOf<Tempo>()
            val meters = mutableListOf<Meter>()
            val programs = mutableListOf<Program>()
            var ordinal = 0
            var globalEnd = 0L
            for (track in 0 until trackCount) {
                require(rd.tag() == "MTrk") { "MIDIトラックの構造が不正です" }
                val size = rd.u32()
                require(size >= 0 && size <= rd.remaining()) { "MIDIトラックが途中で切れています" }
                val limit = rd.pos + size
                data class NoteStart(val tick: Long, val velocity: Int)
                val open = HashMap<Pair<Int, Int>, ArrayDeque<NoteStart>>()
                var tick = 0L
                var running = -1
                while (rd.pos < limit) {
                    tick += rd.vlq(limit)
                    require(tick <= 1_000_000_000L) { "MIDI時間が大きすぎます" }
                    val leading = rd.peek(limit)
                    val status = if (leading and 0x80 != 0) {
                        val value = rd.u8(limit)
                        if (value < 0xf0) running = value else running = -1
                        value
                    } else {
                        require(running in 0x80..0xef) { "MIDIのランニングステータスが不正です" }
                        running
                    }
                    when (status) {
                        0xff -> {
                            val type = rd.u8(limit)
                            val len = rd.vlq(limit).toInt()
                            require(len >= 0 && len <= limit - rd.pos) { "MIDIメタイベントが不正です" }
                            val begin = rd.pos
                            if (type == 0x03) names[track] = decodeTrackName(bytes, begin, len)
                            if (type == 0x51 && len == 3) {
                                val micros = ((bytes[begin].toInt() and 255) shl 16) or
                                    ((bytes[begin + 1].toInt() and 255) shl 8) or (bytes[begin + 2].toInt() and 255)
                                require(micros > 0) { "MIDIテンポが不正です" }
                                tempo.add(Tempo(tick, micros, ordinal++))
                            }
                            if (type == 0x58 && len >= 2) {
                                val beats = bytes[begin].toInt() and 255
                                val power = bytes[begin + 1].toInt() and 255
                                if (beats > 0 && power in 0..7) meters.add(Meter(tick, beats, power))
                            }
                            rd.skip(len)
                        }
                        0xf0, 0xf7 -> { val len = rd.vlq(limit).toInt(); require(len in 0..(limit-rd.pos)); rd.skip(len) }
                        in 0x80..0xef -> {
                            val command = status and 0xf0
                            val channel = status and 15
                            val a = rd.u8(limit)
                            val b = if (command == 0xc0 || command == 0xd0) 0 else rd.u8(limit)
                            if (command == 0xc0 && a in 0..127) programs.add(Program(track, channel, tick, a))
                            if (command == 0x90 && b > 0) {
                                open.getOrPut(channel to a) { ArrayDeque() }.addLast(NoteStart(tick, b))
                            } else if (command == 0x80 || command == 0x90 && b == 0) {
                                val start = open[channel to a]?.pollFirst()
                                if (start != null && tick > start.tick) {
                                    tempParts.getOrPut(track to channel) { mutableListOf() }
                                        .add(StampedNote(a, start.tick, tick, start.velocity))
                                }
                            }
                        }
                        else -> error("非対応のMIDIイベント: 0x${status.toString(16)}")
                    }
                }
                require(rd.pos == limit) { "MIDIトラック終端が不正です" }
                globalEnd = maxOf(globalEnd, tick)
                for ((key, starts) in open) for (start in starts) if (tick > start.tick) {
                    tempParts.getOrPut(track to key.first) { mutableListOf() }
                        .add(StampedNote(key.second, start.tick, tick, start.velocity))
                }
            }
            val parts = mutableListOf<MidiPart>()
            val notes = mutableListOf<RawNote>()
            for ((key, list) in tempParts) {
                require(notes.size + list.size <= MAX_NOTES) { "MIDI音符が多すぎます" }
                val id = parts.size
                val label = names[key.first]?.ifBlank { "パート${key.first + 1}" }
                    ?: "パート${key.first + 1}"
                // Statistics describe the original notes, before selection, HOLD or merging.
                val mean = list.sumOf { it.velocity.toDouble() } / list.size
                val range = list.minOf { it.pitch }..list.maxOf { it.pitch }
                val used = BooleanArray(128)
                for (note in list) used[note.pitch] = true
                val bands = mutableListOf<IntRange>()
                var first = range.first
                var last = first
                for (keyNumber in range) if (used[keyNumber]) {
                    if (key.second != 9 && keyNumber - last > 12) {
                        bands.add(first..last)
                        first = keyNumber
                    }
                    last = keyNumber
                }
                bands.add(first..last)
                parts.add(MidiPart(id, key.first, key.second, label, list.size, mean, range, maxChord(list), bands))
                for (n in list) notes.add(RawNote(id, n.pitch, n.start, n.end, n.velocity))
            }
            require(parts.isNotEmpty()) { "音符が含まれていないMIDIです" }
            return MidiScore(parts, notes, tempo, meters, programs, division, globalEnd,
                bytes.copyOf())
        }
    }

    private class Reader(val data: ByteArray) {
        var pos = 0
        fun remaining() = data.size - pos
        fun skip(n: Int) { require(n >= 0 && n <= remaining()); pos += n }
        fun u8(limit: Int = data.size): Int { require(pos < limit); return data[pos++].toInt() and 255 }
        fun peek(limit: Int): Int { require(pos < limit); return data[pos].toInt() and 255 }
        fun u16(): Int = (u8() shl 8) or u8()
        fun u32(): Int { val n = (u8().toLong() shl 24) or (u8().toLong() shl 16) or
            (u8().toLong() shl 8) or u8().toLong(); require(n <= Int.MAX_VALUE); return n.toInt() }
        fun tag(): String { require(remaining() >= 4); val s = String(data, pos, 4, Charsets.US_ASCII); pos += 4; return s }
        fun vlq(limit: Int): Long {
            var value = 0L
            repeat(4) { i ->
                val b = u8(limit)
                value = (value shl 7) or (b and 127).toLong()
                if (b and 128 == 0) return value
                require(i < 3) { "MIDI可変長数が不正です" }
            }
            error("不正なMIDI可変長数")
        }
    }
}

// Apply only at engine startup. Leave cached plans and MIDI previews untouched.
internal fun MidiPlaybackPlan.withDrumLevel(db: Int): MidiPlaybackPlan {
    val drums = percussion ?: return this
    if (db == 0) return this
    val factor = 10.0.pow(db.coerceIn(-30, 0) / 20.0)
    fun scaled(tracks: List<MidiPercussionTrack>) = tracks.map { it.copy(gain = it.gain * factor) }
    return MidiPlaybackPlan(notes, edges, lengthSamples, peakVoices, partCount, boostedParts, boostDb,
        drums.copy(normalVelocityTracks = scaled(drums.normalVelocityTracks),
            fixedVelocityTracks = scaled(drums.fixedVelocityTracks)))
}
