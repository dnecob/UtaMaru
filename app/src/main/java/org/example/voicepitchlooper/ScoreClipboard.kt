package org.example.voicepitchlooper

/** Headerless Base85. Only whitespace in the transport text is ignored. */
internal object ScoreClipboard {
    private const val MAX_TEXT = ScoreParser.MAX_BEATS * 4 + 64

    fun leadingRests(text: String): Int =
        ScoreParser.parse(splitScoreTextTempo(text).scoreText).indexOfFirst { it.frequency != null }

    fun pack(text: String, fallbackBpm: Double): String {
        require(text.length <= MAX_TEXT)
        val parsed = splitScoreTextTempo(text)
        val notes = ScoreParser.parse(parsed.scoreText)
        val source = if (parsed.bpm == null) text + "@" + formatScoreBpm(fallbackBpm) else text
        require(source.length <= MAX_TEXT)
        val tempo = scoreBpmUnits(parsed.bpm ?: normalizeScoreBpm(fallbackBpm)).toInt()
        return ScoreUm3.pack(source, notes.size, tempo)
    }

    fun unpack(code: String): String {
        require(code.length <= MAX_TEXT * 4)
        val restored = ScoreUm3.unpack(code.filterNot { it.isWhitespace() })
        require(restored.length <= MAX_TEXT)
        val parsed = splitScoreTextTempo(restored)
        require(parsed.bpm != null)
        ScoreParser.parse(parsed.scoreText)
        return restored
    }
}
