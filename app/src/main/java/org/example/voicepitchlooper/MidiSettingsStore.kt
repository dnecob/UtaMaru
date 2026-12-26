package org.example.voicepitchlooper

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri

/** A record's presence is independent of whether its AB repeat is enabled. */
internal data class MidiFileSettings(
    val filename: String,
    val parts: Set<Int>,
    val boosted: Set<Int>,
    val shift: Int,
    val loop: MidiLoop?,
    val legacyBars: Pair<Int, Int>? = null,
    val boostDb: Int = MidiScore.DEFAULT_BOOST_DB,
    val pendingInitialLoop: Boolean = false,
    val partOctaves: Map<Int, Int> = emptyMap(),
    val ceilingKey: Int = 83,
    val bandMoves: Map<Int, List<Int>> = emptyMap(),
    val splitEnabled: Boolean = false,
    val drumDb: Int = 0
) {
    fun loopFor(source: MidiScore): MidiLoop? =
        loop ?: legacyBars?.let { source.legacyBarLoop(it.first, it.second) }

    fun encode(): String {
        val range = loop?.let { "samples,${it.a},${it.b}" }
            ?: legacyBars?.let { "bars,${it.first},${it.second}" } ?: "off"
        // Non-numeric metadata in the boosted-parts field is ignored by older readers.
        // Preserve the five-field record and filenames containing newlines.
        val boostField = (boosted.sorted().map { it.toString() } + "db=$boostDb" + "ceiling=$ceilingKey" + "drum=$drumDb" +
            (if (splitEnabled) listOf("split=1") else emptyList()) +
            bandMoves.map { (id, moves) -> "bands=$id:" + moves.joinToString(":") } +
            partOctaves.toSortedMap().map { (id, shift) -> "oct=$id:$shift" } +
            if (pendingInitialLoop) listOf("autoLoop=1") else emptyList()).joinToString(",")
        return listOf(shift.toString(), parts.sorted().joinToString(","),
            boostField, range, filename).joinToString("\n")
    }

    companion object {
        fun initialLoop(saved: MidiFileSettings?, source: MidiScore, parts: Set<Int>): MidiLoop? =
            if (saved == null) source.selectedNoteRange(parts) ?: MidiLoop(0L, source.durationSamples)
            else saved.loopFor(source)

        /** A never-confirmed, empty/drum-only draft must not lock in a whole-song
         * AB placeholder instead of the first pitched selection's auto range. */
        fun forPartSelection(saved: MidiFileSettings?, source: MidiScore, filename: String,
                             parts: Set<Int>, boosted: Set<Int>, shift: Int, boostDb: Int): MidiFileSettings {
            val needsInitialLoop = saved == null || saved.pendingInitialLoop
            val hasPitched = source.parts.any { it.id in parts && it.channel != 9 }
            val loop = initialLoop(if (needsInitialLoop) null else saved, source, parts)
            return MidiFileSettings(filename, parts, boosted.intersect(parts), shift, loop,
                boostDb = boostDb, drumDb = saved?.drumDb ?: 0, pendingInitialLoop = needsInitialLoop && !hasPitched)
        }

        fun parseParts(value: String): Set<Int> = value.split(',').mapNotNull { it.toIntOrNull() }.toSet()

        fun decode(value: String): MidiFileSettings? = runCatching {
            // The final field can itself contain newlines; it is never split further.
            val fields = value.split('\n', limit = 5)
            require(fields.size == 5)
            val parts = parseParts(fields[1])
            val range = fields[3].split(',')
            var loop: MidiLoop? = null
            var legacy: Pair<Int, Int>? = null
            when (range[0]) {
                "samples" -> {
                    require(range.size == 3)
                    val a = range[1].toLong(); val b = range[2].toLong()
                    require(a >= 0 && b > a)
                    loop = MidiLoop(a, b)
                }
                "bars" -> {
                    require(range.size == 3)
                    val a = range[1].toInt(); val b = range[2].toInt()
                    require(a > 0 && b >= a)
                    legacy = a to b
                }
                "off" -> require(range.size == 1)
                else -> error("Invalid MIDI range")
            }
            val boostDb = fields[2].split(',').firstOrNull { it.startsWith("db=") }
                ?.substringAfter("db=")?.toIntOrNull()
                ?.coerceIn(MidiScore.MIN_BOOST_DB, MidiScore.MAX_BOOST_DB)
                ?: MidiScore.DEFAULT_BOOST_DB
            MidiFileSettings(fields[4], parts, parseParts(fields[2]).intersect(parts),
                fields[0].toInt().coerceIn(-2, 0), loop, legacy, boostDb,
                pendingInitialLoop = "autoLoop=1" in fields[2].split(','),
                splitEnabled = "split=1" in fields[2].split(','),
                bandMoves = fields[2].split(',').mapNotNull { token ->
                    if (!token.startsWith("bands=")) return@mapNotNull null
                    val pieces = token.substringAfter('=').split(':')
                    val id = pieces.first().toIntOrNull() ?: return@mapNotNull null
                    val moves = pieces.drop(1).map { it.toIntOrNull() ?: return@mapNotNull null }
                    if (id >= 0 && moves.size in 2..10 && moves.all { it in -10..0 }) id to moves else null
                }.toMap(),
                drumDb = fields[2].split(',').firstOrNull { it.startsWith("drum=") }
                    ?.substringAfter('=')?.toIntOrNull()?.takeIf { it in -30..0 } ?: 0,
                ceilingKey = fields[2].split(',').firstOrNull { it.startsWith("ceiling=") }
                    ?.substringAfter('=')?.toIntOrNull()?.takeIf { it in 0..127 } ?: 83,
                partOctaves = fields[2].split(',').mapNotNull { token ->
                    if (!token.startsWith("oct=")) return@mapNotNull null
                    val id = token.substringAfter('=').substringBefore(':').toIntOrNull() ?: return@mapNotNull null
                    val shift = token.substringAfter(':', "").toIntOrNull() ?: return@mapNotNull null
                    if (id >= 0 && shift in -10..3 && shift != 0) id to shift else null
                }.toMap())
        }.getOrNull()
    }
}

/** Per-file settings and the last selection, in the existing private preferences. */
internal class MidiSettingsStore(private val context: Context, private val prefs: SharedPreferences) {
    data class Record(val uri: Uri, val settings: MidiFileSettings)

    private companion object {
        const val PREFIX = "midi_file_settings:"
        const val LAST = "midi_uri"
        const val MIGRATED = "midi_file_settings_migrated_v1"
    }

    init { migrate() }

    private fun key(uri: Uri) = PREFIX + uri.toString()

    private fun record(key: String, value: Any?): Record? {
        if (!key.startsWith(PREFIX) || value !is String) return null
        val settings = MidiFileSettings.decode(value) ?: return null
        return Record(Uri.parse(key.removePrefix(PREFIX)), settings)
    }

    private fun records(): List<Record> = prefs.all.mapNotNull { (key, value) -> record(key, value) }

    private fun exact(uri: Uri): Record? = record(key(uri), prefs.getString(key(uri), null))

    fun find(uri: Uri?): Record? {
        if (uri == null) return null
        return exact(uri) ?: records().firstOrNull { MidiLibrary.sameFile(context, it.uri, uri) }
    }

    fun last(): Record? = prefs.getString(LAST, null)?.let { find(Uri.parse(it)) }

    fun save(uri: Uri, settings: MidiFileSettings, makeLast: Boolean = true) {
        val edit = prefs.edit()
        // Replace aliases of the same file rather than keeping multiple independent copies.
        records().filter { it.uri != uri && MidiLibrary.sameFile(context, it.uri, uri) }
            .forEach { edit.remove(key(it.uri)) }
        edit.putString(key(uri), settings.encode())
        if (makeLast) edit.putString(LAST, uri.toString())
        edit.apply()
    }

    /** Call only after a successful full library scan, never on the filtered search results. */
    fun prune(entries: List<MidiLibrary.Entry>) {
        val contains = MidiLibrary.membership(context, entries)
        val edit = prefs.edit()
        prefs.all.keys.filter { it.startsWith(PREFIX) }.forEach { key ->
            if (!contains(Uri.parse(key.removePrefix(PREFIX)))) edit.remove(key)
        }
        val lastUri = prefs.getString(LAST, null)?.let(Uri::parse)
        if (lastUri != null && !contains(lastUri)) edit.remove(LAST)
        edit.apply()
    }

    private fun migrate() {
        if (prefs.getBoolean(MIGRATED, false)) return
        val edit = prefs.edit()
        val uri = prefs.getString(LAST, null)?.let(Uri::parse)
        if (uri != null && exact(uri) == null) {
            val parts = MidiFileSettings.parseParts(prefs.getString("midi_parts", "").orEmpty())
            val boosted = MidiFileSettings.parseParts(prefs.getString("midi_boosted_parts", "").orEmpty())
            var loop: MidiLoop? = null
            var legacy: Pair<Int, Int>? = null
            if (prefs.contains("midi_loop_a_samples")) {
                val a = prefs.getLong("midi_loop_a_samples", -1L)
                val b = prefs.getLong("midi_loop_b_samples", -1L)
                if (a >= 0 && b > a) loop = MidiLoop(a, b)
            } else {
                val a = prefs.getInt("midi_loop_a", 0); val b = prefs.getInt("midi_loop_b", 0)
                if (a > 0 && b >= a) legacy = a to b
            }
            val settings = MidiFileSettings(prefs.getString("midi_filename", "").orEmpty(),
                parts, boosted.intersect(parts), prefs.getInt("midi_octave_shift", 0).coerceIn(-2, 0),
                loop, legacy)
            edit.putString(key(uri), settings.encode())
        }
        // Migrate atomically, so deleted records cannot reappear from the legacy fields.
        listOf("midi_parts", "midi_boosted_parts", "midi_octave_shift", "midi_filename",
            "midi_loop_a_samples", "midi_loop_b_samples", "midi_loop_a", "midi_loop_b",
            "midi_dynamics_enabled").forEach { edit.remove(it) }
        edit.putBoolean(MIGRATED, true).apply()
    }
}
