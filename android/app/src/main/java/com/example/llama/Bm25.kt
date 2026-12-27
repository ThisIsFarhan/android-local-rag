package com.example.llama

import kotlin.math.ln

data class Chunk(val id: Int, val text: String)

private val STOPWORDS = ("a an the is are was were be been had has have do did does of to in on at for " +
    "and or by it its this that with from so as into than how what why when who which " +
    "she he her again").split(" ").toSet()

/** Very light suffix stripping, so that "drain" matches "draining". */
private fun stem(word: String): String {
    var w = word
    if (w.length > 5 && w.endsWith("ing")) w = w.dropLast(3)
    else if (w.length > 4 && w.endsWith("ed")) w = w.dropLast(2)
    else if (w.length > 3 && w.endsWith("s") && !w.endsWith("ss")) w = w.dropLast(1)
    if (w.length > 3 && w.endsWith("e")) w = w.dropLast(1)
    return w
}

fun tokenize(text: String): List<String> =
    text.lowercase()
        .split(Regex("[^\\p{L}\\p{N}]+"))
        .filter { it.isNotEmpty() && it !in STOPWORDS }
        .map(::stem)

/** One chunk per paragraph (paragraphs are separated by a blank line). */
fun splitIntoChunks(document: String): List<Chunk> =
    document.split(Regex("\\r?\\n\\s*\\r?\\n"))
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .mapIndexed { i, text -> Chunk(i, text) }

class Bm25(
    private val corpus: List<Chunk>,
    private val k1: Double = 1.5,
    private val b: Double = 0.75
) {
    private val tf = corpus.map { c -> tokenize(c.text).groupingBy { it }.eachCount() }
    private val len = tf.map { it.values.sum() }
    private val avgLen = len.average()
    private val idf = tf.flatMap { it.keys }.groupingBy { it }.eachCount()
        .mapValues { (_, df) -> ln(1.0 + (corpus.size - df + 0.5) / (df + 0.5)) }

    val size: Int get() = corpus.size

    fun search(query: String, topK: Int = 3): List<Pair<Chunk, Double>> {
        val terms = tokenize(query).distinct()
        return corpus.indices.map { i ->
            val norm = k1 * (1 - b + b * len[i] / avgLen)
            corpus[i] to terms.sumOf { t ->
                val f = tf[i][t] ?: 0
                (idf[t] ?: 0.0) * f * (k1 + 1) / (f + norm)
            }
        }.filter { it.second > 0 }.sortedByDescending { it.second }.take(topK)
    }
}
