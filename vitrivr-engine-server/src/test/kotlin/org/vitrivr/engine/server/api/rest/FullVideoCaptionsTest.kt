package org.vitrivr.engine.server.api.rest

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.vitrivr.engine.server.api.rest.handlers.*

class FullVideoCaptionsTest {
    @Test
    fun reviewsEveryCharacterAndCombinesEvidenceFromDifferentWindows() = runBlocking {
        val timeline = (0 until 200).map { index ->
            val text = when (index) {
                17 -> "🎞".repeat(1400) + "The workshop is in Kyoto."
                183 -> "They are weaving a basket."
                else -> "Shot $index. " + "A person walks past the camera. ".repeat(8)
            }
            IndexedVideoCaption(text, "shot-$index", if (index == 17) null else index.toDouble())
        }
        val seen = mutableMapOf<String, StringBuilder>()
        var windowsRead = 0
        val answer = answerFullTimeline(timeline) { window, selecting ->
            if (selecting) {
                windowsRead++
                window.forEach { seen.getOrPut(it.shotId) { StringBuilder() }.append(it.text) }
                CitedCaptionAnswer("", window.filter { "Kyoto" in it.text || "basket" in it.text })
            } else {
                assertTrue(window.any { "Kyoto" in it.text })
                assertTrue(window.any { "basket" in it.text })
                assertTrue(timeline[2] in window, "Opening context should survive even when omitted from the selection")
                CitedCaptionAnswer("Kyoto", window.filter { "Kyoto" in it.text || "basket" in it.text })
            }
        }
        assertTrue(windowsRead > 1)
        for (caption in timeline) assertEquals(caption.text, seen[caption.shotId]?.toString(), caption.shotId)
        assertEquals("Kyoto", answer?.answer)
        assertEquals(listOf(null, 183.0), answer?.evidence?.map { it.startSeconds })
    }

    @Test
    fun overlapsIndependentWindowsAndKeepsEvidenceInTimelineOrder() = runBlocking {
        val captions = (0 until 40).map { IndexedVideoCaption("x".repeat(900), it.toString(), it.toDouble()) }
        val secondWindowStarted = CompletableDeferred<Unit>()
        val result = withTimeout(5000) {
            answerFullTimeline(captions) { window, selecting ->
                if (selecting) {
                    if (window.first().shotId == "0") secondWindowStarted.await() else secondWindowStarted.complete(Unit)
                    CitedCaptionAnswer("", listOf(window.first()))
                } else {
                    CitedCaptionAnswer("answer", listOf(window.first(), window.last()))
                }
            }
        }
        val evidence = requireNotNull(result).evidence
        assertEquals(2, evidence.size)
        assertEquals(evidence.sortedBy { it.startSeconds }, evidence)
    }

    @Test
    fun sendsAShortVideoTogetherAndRequiresACitation() = runBlocking {
        val short = listOf(IndexedVideoCaption("A basket.", "a", 0.0))
        assertNull(answerFullTimeline(short) { batch, selecting ->
            assertEquals(short, batch)
            assertFalse(selecting)
            CitedCaptionAnswer("Unknown", emptyList())
        })
        assertNull(answerFullTimeline(emptyList()) { _, _ -> error("Unexpected model call") })
    }
}
