package org.vitrivr.engine.server.api.rest.handlers

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runInterruptible
import org.vitrivr.engine.core.context.Context
import org.vitrivr.engine.core.model.content.impl.memory.InMemoryTextContent
import org.vitrivr.engine.core.model.retrievable.Retrievable
import org.vitrivr.engine.core.operators.Operator
import org.vitrivr.engine.core.operators.OperatorFactory

/** Combine visual scene retrieval and independent full-text searches over indexed captions. */
internal class QuestionCandidatesFactory(private val models: Map<String, FrameReranker>) : OperatorFactory {
    override fun newOperator(name: String, inputs: Map<String, Operator<out Retrievable>>, context: Context): Operator<out Retrievable> {
        val parameters = context.local[name].orEmpty()
        val question = parameters["question"].orEmpty().trim()
        require(question.length in 1..4000 && inputs.isEmpty()) { "QuestionCandidates requires a question and no upstream input." }
        val model = requireNotNull(models[parameters["model"]]) { "Unknown caption question model." }
        val captionField = requireNotNull(model.captionField) { "An indexed caption field is required." }
        val limit = (parameters["limit"] ?: "100").toInt()
        require(limit in 1..MAX_CAPTION_CANDIDATES)
        return object : Operator.Nullary<Retrievable> {
            override val name = name
            override fun toFlow(scope: CoroutineScope) = flow {
                val plan = runInterruptible(Dispatchers.IO) { model.describeSearchScene(question) }
                val searches = listOf("siglip2" to plan.scene) + plan.keywords.map { captionField to it }
                val ranked = searches.map { (fieldName, text) ->
                    val field = requireNotNull(context.schema[fieldName]) { "Missing search field '$fieldName'." }
                    val filter = context.filters[name]
                    val local = context.copy(local = mapOf(fieldName to mapOf("limit" to limit.toString())),
                        filters = filter?.let { mapOf(fieldName to it) }.orEmpty())
                    field.getRetrieverForContent(mapOf("text" to InMemoryTextContent(text)), local).toFlow(scope).toList()
                }
                // Round-robin gives caption-only hits a place in the bounded scoring batch.
                val seen = mutableSetOf<java.util.UUID>()
                for (index in 0 until limit) for (list in ranked) {
                    val shot = list.getOrNull(index) ?: continue
                    if (seen.add(shot.id)) emit(shot)
                    if (seen.size >= limit) return@flow
                }
            }
        }
    }
}
