package dev.burooj.cockpitradio.wake

import java.text.Normalizer

/**
 * Turns a phrase into the wake model's own pieces, so a name can be added on the phone.
 *
 * The model's vocabulary is a SentencePiece unigram one: of all the ways to cut a phrase into known pieces, the one
 * whose scores add up highest is the one the model was trained on.
 *
 * @param pieces each piece and its score, in the order of the model's token IDs.
 */
class WakeSpelling(
    pieces: List<Pair<String, Float>>,
) {
    private class Piece(
        val token: Int,
        val score: Float,
    )

    private val byText = pieces.withIndex().filter { (id, _) -> id >= FIRST_REAL }.associate { (id, p) -> p.first to Piece(id, p.second) }
    private val longest = byText.keys.maxOf { it.length }

    /** The tokens for [phrase], or null when nothing in it can be spoken. */
    fun tokens(phrase: String): IntArray? {
        val text = clean(phrase).ifEmpty { return null }.split(' ').joinToString("") { "$SPACE$it" }
        val best = FloatArray(text.length + 1) { Float.NEGATIVE_INFINITY }
        val cameFrom = IntArray(text.length + 1)
        val token = IntArray(text.length + 1)
        best[0] = 0f
        for (end in 1..text.length) {
            for (start in maxOf(0, end - longest) until end) {
                if (best[start] == Float.NEGATIVE_INFINITY) continue
                val piece = byText[text.substring(start, end)] ?: continue
                if (best[start] + piece.score > best[end]) {
                    best[end] = best[start] + piece.score
                    cameFrom[end] = start
                    token[end] = piece.token
                }
            }
        }
        if (best[text.length] == Float.NEGATIVE_INFINITY) return null
        return generateSequence(text.length) { cameFrom[it] }
            .takeWhile { it > 0 }
            .map { token[it] }
            .toList()
            .asReversed()
            .toIntArray()
    }

    companion object {
        /** After blank, start and unknown. */
        private const val FIRST_REAL = 3
        private const val SPACE = '▁'

        /** Upper case, unaccented, letters and apostrophes only: all the model knows. */
        fun clean(phrase: String): String =
            Normalizer
                .normalize(phrase, Normalizer.Form.NFD)
                .uppercase()
                .replace(Regex("\\p{M}+"), "")
                .replace(Regex("[^A-Z' ]+"), " ")
                .trim()
                .replace(Regex(" +"), " ")

        fun parse(piecesFile: String): WakeSpelling =
            WakeSpelling(
                piecesFile.lineSequence().filter { it.isNotEmpty() }.map { line ->
                    val (piece, score) = line.split('\t')
                    piece to score.toFloat()
                }.toList(),
            )
    }
}
