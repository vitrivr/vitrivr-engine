package org.vitrivr.engine.server.api.rest.handlers

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runInterruptible
import java.util.UUID
import org.vitrivr.engine.core.model.metamodel.Schema
import org.vitrivr.engine.core.model.types.Value
import io.github.oshai.kotlinlogging.KotlinLogging
import org.vitrivr.engine.module.features.feature.external.implementations.vlm.OpenAiVlmClient
import org.vitrivr.engine.module.features.feature.external.implementations.vlm.VlmRequestException
import org.vitrivr.engine.core.context.Context
import org.vitrivr.engine.core.model.retrievable.Retrievable
import org.vitrivr.engine.core.model.retrievable.attributes.ScoreAttribute
import org.vitrivr.engine.core.model.retrievable.attributes.PropertyAttribute
import org.vitrivr.engine.core.operators.Operator
import org.vitrivr.engine.core.operators.OperatorFactory
import org.vitrivr.engine.core.operators.general.Transformer

/** Rank a block's shortlisted shots by evidence in their indexed captions. */
internal class CaptionQuestionFactory(
    private val models: Map<String, FrameReranker>,
    private val answerers: Map<String, VideoQuestionAnswerer>
) : OperatorFactory {
    private val logger = KotlinLogging.logger {}

    private data class VideoFinding(val answer: String, val evidence: String, val contextual: Boolean)

    override fun newOperator(name: String, inputs: Map<String, Operator<out Retrievable>>, context: Context): Transformer {
        val candidates = requireNotNull(inputs["in"]) { "CaptionQuestion requires a candidate input." }
        val params = context.local[name].orEmpty()
        val question = params["question"].orEmpty().trim()
        require(question.length in 1..4000) { "Enter a question between 1 and 4000 characters." }
        val model = requireNotNull(models[params["model"]]) { "Unknown caption question model for this schema." }
        return object : Transformer {
            override val name = name
            override val input = candidates
            override fun toFlow(scope: CoroutineScope) = flow {
                val shots = input.toFlow(scope).take(MAX_CAPTION_CANDIDATES).toList().distinctBy { it.id }
                if (shots.isEmpty()) return@flow
                val matches = model.answerCaptions(context.schema, shots.map { it.id.toString() }, question)
                val videoCandidates = if (matches.isEmpty()) shots else shots.filter { it.id.toString() in matches }
                    .sortedByDescending { matches.getValue(it.id.toString()).score }
                val alias = params.getValue("model")
                val videoEvidence = answerers[alias]?.let { answerer ->
                    withContext(Dispatchers.IO) { videoAnswers(context.schema, videoCandidates, question, model, answerer, matches) }
                }.orEmpty()
                val ranked = shots.mapNotNull { shot ->
                    val match = matches[shot.id.toString()]
                    val video = if (match?.answer == null) videoEvidence[shot.id] else null
                    if (match == null && video == null) return@mapNotNull null
                    val answer = video?.answer ?: match?.answer
                    val prefix = "captionQuestion.$name"
                    val properties = shot.filteredAttributes(PropertyAttribute::class.java)
                        .flatMap { it.properties.entries }.associate { it.toPair() } + mapOf(
                            "$prefix.question" to question,
                            "$prefix.answer" to answer.orEmpty(),
                            "$prefix.caption" to (video?.evidence ?: requireNotNull(match).caption),
                            "$prefix.source" to when { video == null -> "shot"; video.contextual -> "videoContext"; else -> "video" }
                        )
                    // Put direct answers ahead of related scenes with an unspecified answer.
                    val tier = when { answer == null -> 0; video?.contextual == true -> 1; else -> 2 }
                    val score = (tier + (match?.score ?: 0.01)) / 3
                    score to shot.copy(attributes = shot.attributes.filterNot { it is ScoreAttribute || it is PropertyAttribute }.toSet() +
                        ScoreAttribute.Similarity(score) + PropertyAttribute(properties))
                }.sortedByDescending { it.first }
                for ((_, shot) in ranked) emit(shot)
            }
        }
    }

    private suspend fun videoAnswers(schema: Schema, shots: List<Retrievable>, question: String,
                             model: FrameReranker, answerer: VideoQuestionAnswerer,
                             matches: Map<String, OpenAiVlmClient.CaptionAnswer>): Map<UUID, VideoFinding> {
        if (shots.isEmpty()) return emptyMap()
        val reader = schema.connection.getRetrievableReader()
        val parents = reader.getConnections(shots.map { it.id }, listOf("partOf"), emptyList())
            .associate { it.subjectId to it.objectId }
        // For equally strong shots, review the video with more corroborating scenes first.
        val groups = shots.filter { it.id in parents }.groupBy { parents.getValue(it.id) }
        val videos = groups.entries.sortedWith(compareByDescending<Map.Entry<UUID, List<Retrievable>>> {
            matches[it.value.first().id.toString()]?.score ?: 0.0
        }.thenByDescending { it.value.size })
        val limit = if (matches.values.any { it.answer != null }) 3 else 6
        for (batch in videos.take(limit).chunked(3)) {
            val anchors = batch.associate { (parent, ranked) -> parent to ranked.first().id }
            val answers = reviewVideos(schema, anchors, question, model, answerer)
            if (answers.isEmpty()) continue
            val eligible = if (matches.isEmpty()) anchors.values else shots.map { it.id }
            return eligible.mapNotNull { id -> parents[id]?.let(answers::get)?.let { id to it } }.toMap()
        }
        return emptyMap()
    }

    private suspend fun reviewVideos(schema: Schema, anchors: Map<UUID, UUID>, question: String,
                                     model: FrameReranker, answerer: VideoQuestionAnswerer): Map<UUID, VideoFinding> {
        val entries = anchors.entries.toList().mapConcurrent { (parent, anchor) ->
            val time = schema["time"]?.getReader()
            val ids = schema.connection.getRetrievableReader().getConnections(emptyList(), listOf("partOf"), listOf(parent)).map { it.subjectId }.distinct().toList()
            if (ids.isEmpty()) return@mapConcurrent null
            val descriptions = ids.chunked(1000).flatMap { batch ->
                val starts = time?.getAllForRetrievable(batch)?.mapNotNull { descriptor ->
                    val nanos = (descriptor.values()["start"] as? Value.Long)?.value ?: return@mapNotNull null
                    descriptor.retrievableId?.let { it.toString() to nanos / 1e9 }
                }?.toMap().orEmpty()
                model.indexedCaptions(schema, batch.map(UUID::toString)).map { (id, text) ->
                    IndexedVideoCaption(text, id, starts[id])
                }
            }.sortedWith(compareBy<IndexedVideoCaption> { it.startSeconds ?: Double.POSITIVE_INFINITY }.thenBy { it.shotId })
            val scene = descriptions.firstOrNull { it.shotId == anchor.toString() }
            val result = try {
                answerer.answerTimeline(question, descriptions, scene) ?: return@mapConcurrent null
            } catch (error: VlmRequestException) {
                logger.warn(error) { "Video-level caption answer unavailable for $parent" }
                return@mapConcurrent null
            }
            val evidence = (result.evidence + listOfNotNull(scene)).distinct()
                .joinToString("\n") { it.timestampedText() }
            parent to VideoFinding(result.answer, evidence, contextual = scene?.text?.contains(result.answer, ignoreCase = true) != true)
        }.filterNotNull()
        val accepted = runInterruptible {
            model.verifyVideoAnswers(question, entries.map { (_, finding) ->
                OpenAiVlmClient.CaptionAnswer(1.0, finding.answer, finding.evidence)
            })
        }
        return entries.mapIndexedNotNull { index, (parent, finding) ->
            when (accepted[index]) {
                OpenAiVlmClient.AnswerSupport.NONE -> null
                OpenAiVlmClient.AnswerSupport.CONTEXT -> parent to finding.copy(contextual = true)
                OpenAiVlmClient.AnswerSupport.DIRECT -> parent to finding
            }
        }.toMap()
    }
}
