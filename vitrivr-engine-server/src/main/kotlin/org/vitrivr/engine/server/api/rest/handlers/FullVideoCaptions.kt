package org.vitrivr.engine.server.api.rest.handlers

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonPrimitive

internal data class IndexedVideoCaption(val text: String, val shotId: String, val startSeconds: Double?)
internal fun IndexedVideoCaption.timestampedText(): String {
    val seconds = startSeconds?.toInt() ?: return text
    return "%d:%02d  %s".format(seconds / 60, seconds % 60, text)
}

internal data class CitedCaptionAnswer(val answer: String, val evidence: List<IndexedVideoCaption>)

// Leave room for the question, instructions, model output, and JSON framing.
private const val BATCH_BYTES = 24_000
private const val MAX_PASS_CITATIONS = 5

private fun IndexedVideoCaption.requestBytes() = JsonPrimitive(text).toString().toByteArray().size + 128

/** Keep ordinary captions intact. Split unusually long captions without dropping characters or splitting surrogate pairs. */
private fun IndexedVideoCaption.pieces(): List<IndexedVideoCaption> {
    if (requestBytes() <= 2000) return listOf(this)
    val codePoints = text.codePoints().iterator()
    return buildList {
        while (codePoints.hasNext()) {
            val part = StringBuilder()
            while (codePoints.hasNext() && part.length < 300) part.appendCodePoint(codePoints.nextInt())
            add(copy(text = part.toString()))
        }
    }
}

private fun batches(captions: List<IndexedVideoCaption>): List<List<IndexedVideoCaption>> {
    val result = mutableListOf<List<IndexedVideoCaption>>()
    var batch = mutableListOf<IndexedVideoCaption>()
    var bytes = 0
    for (caption in captions) {
        val cost = caption.requestBytes()
        if (batch.isNotEmpty() && bytes + cost > BATCH_BYTES) {
            result.add(batch)
            batch = mutableListOf()
            bytes = 0
        }
        batch.add(caption)
        bytes += cost
    }
    if (batch.isNotEmpty()) result.add(batch)
    return result
}

/** Every caption is read on the first pass. Later passes combine original cited passages from across the video. */
internal suspend fun answerFullTimeline(
    captions: List<IndexedVideoCaption>,
    ask: suspend (List<IndexedVideoCaption>, selectEvidence: Boolean) -> CitedCaptionAnswer
): CitedCaptionAnswer? {
    var passages = captions.flatMap { it.pieces() }
    val opening = passages.take(4)
    while (passages.isNotEmpty()) {
        val windows = batches(passages)
        if (windows.size == 1) return ask(windows.single(), false).takeIf { it.answer.isNotBlank() && it.evidence.isNotEmpty() }
        val selected = windows.mapConcurrent { window -> ask(window, true).evidence.take(MAX_PASS_CITATIONS) }.flatten()
        // Preserve establishing captions when repeated shots of the activity dominate a long video.
        val withOpening = (opening + selected).distinct()
        passages = if (withOpening.sumOf { it.requestBytes().toLong() } <= BATCH_BYTES) withOpening else selected
    }
    return null
}

/** Await independent requests in input order; each model client controls concurrent inference. */
internal suspend fun <T, R> List<T>.mapConcurrent(transform: suspend (T) -> R): List<R> = coroutineScope {
    map { item -> async { transform(item) } }.awaitAll()
}
