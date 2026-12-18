// merges the official lines the aligner anchored with every heard line it could not map to the original song, so a
// remix verse, intro or badly misheard tail is kept in place instead of being dropped when only part of the song aligns

package com.mochyy.mochymusic.lyrics

internal object LyricsAssembly {
    private const val MinWordMs = 120L

    fun uncoveredIndices(heard: List<HeardLine>, coveredHeardLines: Set<Int>): List<Int> {
        val out = ArrayList<Int>()
        for (index in heard.indices) {
            if (index !in coveredHeardLines && heard[index].words.isNotEmpty()) out += index
        }
        return out
    }

    /**
     * [aligned] are the official lines written from matched anchors (null when nothing aligned), [coveredHeardLines]
     * are the indices of [heard] those official lines replaced. Every other heard line is written with its clean text
     * or its repaired text ([repairedUncovered], one per uncovered index) and interleaved by its own heard time.
     */
    fun merge(
        heard: List<HeardLine>,
        aligned: List<List<HeardWord>>?,
        coveredHeardLines: Set<Int>,
        cleanedHeardTexts: List<String>,
        repairedUncovered: List<String>?,
    ): List<List<HeardWord>> {
        val entries = ArrayList<Pair<Long, List<HeardWord>>>()
        aligned?.forEach { line ->
            if (line.isNotEmpty()) entries += line.first().startMs to line
        }
        val uncovered = uncoveredIndices(heard, coveredHeardLines)
        val useRepair = repairedUncovered != null && repairedUncovered.size == uncovered.size
        for ((position, index) in uncovered.withIndex()) {
            val raw = if (useRepair) repairedUncovered[position] else cleanedHeardTexts.getOrElse(index) { "" }
            val text = LyricsFinder.tidyText(raw)
            if (text.isBlank()) continue
            val heardLine = heard[index]
            val heardClean = cleanedHeardTexts.getOrElse(index) { LyricsFinder.tidyText(heardLine.text) }
            val words = if (text.equals(heardClean, ignoreCase = true)) {
                heardLine.words.map { HeardWord(LyricsFinder.tidyText(it.text), it.startMs, it.endMs) }
                    .filter { it.text.isNotBlank() }
            } else {
                fitWords(text, heardLine.words)
            }
            if (words.isNotEmpty()) entries += words.first().startMs to words
        }
        // stable sort: aligned and heard lines starting together keep their natural order
        return entries.sortedBy { it.first }.map { it.second }
    }

    /** Puts corrected text on the heard line's own clock: equal word counts keep exact heard times, else share span. */
    fun fitWords(text: String, heard: List<HeardWord>): List<HeardWord> {
        if (text.isBlank() || heard.isEmpty()) return emptyList()
        val pieces = text.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (pieces.isEmpty()) return emptyList()
        if (pieces.size == heard.size) {
            return heard.mapIndexed { index, word -> HeardWord(pieces[index], word.startMs, word.endMs) }
        }
        return distribute(pieces, heard.first().startMs, heard.last().endMs)
    }

    private fun distribute(pieces: List<String>, fromMs: Long, toMs: Long): List<HeardWord> {
        val span = (toMs - fromMs).coerceAtLeast(pieces.size * MinWordMs)
        val totalChars = pieces.sumOf { it.length }.coerceAtLeast(1)
        var at = fromMs
        val words = ArrayList<HeardWord>(pieces.size)
        for (piece in pieces) {
            val share = piece.length.toFloat() / totalChars
            val end = (at + (span * share).toLong()).coerceAtLeast(at + MinWordMs)
            words += HeardWord(piece, at, end)
            at = end
        }
        return words
    }
}
