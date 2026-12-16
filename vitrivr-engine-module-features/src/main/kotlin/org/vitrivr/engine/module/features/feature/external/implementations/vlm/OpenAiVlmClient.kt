package org.vitrivr.engine.module.features.feature.external.implementations.vlm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import org.vitrivr.engine.core.model.content.element.ImageContent
import org.vitrivr.engine.core.source.file.MimeType
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Sends image and video description requests to an OpenAI-compatible chat API.
 * The client can be shared across indexing workers and limits concurrent requests.
 *
 * @author Rahel Arnold
 */
class OpenAiVlmClient(
    baseUrl: String,
    private val model: String,
    private val prompt: String,
    private val promptVersion: String,
    private val maxOutputTokens: Int,
    private val timeout: Duration,
    maxConcurrentRequests: Int,
    private val disableThinking: Boolean = false
) : VlmService {
    private val endpoint = URI.create(baseUrl.trimEnd('/') + "/chat/completions")
    private val permits = Semaphore(maxConcurrentRequests, true)

    init {
        require(endpoint.scheme in setOf("http", "https") && endpoint.host != null &&
            endpoint.userInfo == null && endpoint.query == null && endpoint.fragment == null) {
            "VLM baseUrl must be an HTTP(S) API base URL."
        }
        require(model.isNotBlank() && prompt.isNotBlank() && promptVersion.isNotBlank())
        require(maxOutputTokens > 0 && timeout.toMillis() > 0 && maxConcurrentRequests > 0)
    }

    override fun describe(image: ImageContent): VlmDescription = describe(image.toBytes(), MimeType.PNG)

    fun describe(image: ByteArray, format: MimeType): VlmDescription {
        require(format in setOf(MimeType.PNG, MimeType.JPEG, MimeType.JPG)) { "VLM images must be JPEG or PNG." }
        return describeMedia(image, format, "image_url")
    }

    fun describeVideo(clip: ByteArray): VlmDescription = describeMedia(clip, MimeType.MP4, "video_url")

    /** Answers a question using textual context and optional media in the supplied order. */
    fun answerQuestion(context: JsonObject, media: List<Pair<ByteArray, MimeType>>): String {
        val mediaParts = media.map { (bytes, format) ->
            val type = when (format) {
                MimeType.MP4 -> "video_url"
                MimeType.PNG, MimeType.JPG, MimeType.JPEG -> "image_url"
                else -> throw IllegalArgumentException("VLM question answering accepts MP4, PNG, and JPEG.")
            }
            mediaPart(bytes, format, type)
        }
        fun requestAnswer(instruction: String): JsonObject? {
            val text = "$instruction\nQuestion and evidence metadata (JSON): $context"
            val response = complete(listOf(textPart(text)) + mediaParts)
            return (response["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
        }

        val firstChoice = requestAnswer(prompt)
        val choice = if (firstChoice?.string("finish_reason") == "length") {
            requestAnswer(
                "$prompt\nFor this response, summarize the answer in at most two short sentences. " +
                    "Cite at most three pieces of evidence in total and complete the JSON object."
            )
        } else {
            firstChoice
        }
        val finishReason = choice?.string("finish_reason")
        if (finishReason == "length") {
            throw VlmRequestException("VLM answer exceeded the $maxOutputTokens-token output limit after a concise retry.")
        }
        if (finishReason != null && finishReason != "stop") {
            throw VlmRequestException("VLM did not complete the answer (finish reason: $finishReason).")
        }
        return (choice?.get("message") as? JsonObject)?.string("content")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw VlmRequestException("VLM returned no answer text.")
    }

    private fun describeMedia(bytes: ByteArray, format: MimeType, partType: String): VlmDescription {
        val response = complete(mediaParts(bytes, format, partType, prompt))
        val choice = (response["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
        val message = choice?.get("message") as? JsonObject
        val text = message?.string("content")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw VlmRequestException("VLM returned no description text.")
        val finishReason = choice.string("finish_reason")
        if (finishReason != null && finishReason != "stop") {
            throw VlmRequestException("VLM did not complete the description (finish reason: $finishReason).")
        }
        return VlmDescription(text, response.string("model") ?: model, promptVersion, buildJsonObject {
            put("requestedModel", model)
            put("generatedAt", Instant.now().toString())
            put("maxOutputTokens", maxOutputTokens)
            put("temperature", 0)
            put("disableThinking", disableThinking)
            if (partType == "video_url") put("inputMediaType", format.mimeType)
            response.string("id")?.let { put("responseId", it) }
            finishReason?.let { put("finishReason", it) }
            (response["usage"] as? JsonObject)?.let { put("usage", it) }
        })
    }

    /** Evaluates the relevance of one image to the original text query. */
    fun scoreImage(image: ByteArray, format: MimeType, query: String): Double {
        require(format in setOf(MimeType.PNG, MimeType.JPEG, MimeType.JPG)) { "VLM images must be JPEG or PNG." }
        require(query.isNotBlank())
        val instruction = "$prompt\nSearch query (JSON string): ${JsonPrimitive(query)}"
        return relevanceScore(mediaParts(image, format, "image_url", instruction))
    }

    /** Scores each caption independently and returns the scores in the same order. */
    fun scoreCaptions(captions: List<String>, query: String, maxMatches: Int? = null): List<Double> {
        require(captions.isNotEmpty() && captions.all { it.isNotBlank() } && query.isNotBlank())
        require(maxMatches == null || maxMatches > 0)
        val matchLimit = maxMatches?.coerceAtMost(captions.size)
        val numberedCaptions = buildJsonObject {
            captions.forEachIndexed { index, caption -> put((index + 1).toString(), caption) }
        }
        val outputInstruction = if (matchLimit == null) {
            "Return a compact JSON object mapping only IDs with supporting evidence to integer scores from 1 to 100."
        } else {
            "Consider every caption. Select only the strongest matches, at most $matchLimit distinct IDs, " +
                "even when more captions are relevant. Omit weak matches. " +
                "Return a compact JSON object mapping selected IDs to integer scores from 1 to 100."
        }
        val instruction = """
            $prompt
            $outputInstruction
            Omit IDs whose captions provide no support. Only use IDs from the supplied captions.
            Search query (JSON string): ${JsonPrimitive(query)}
            Captions by shot ID (JSON object): $numberedCaptions
        """.trimIndent()
        val scoreSchema = buildJsonObject {
            put("type", "integer")
            put("minimum", 1)
            put("maximum", 100)
        }
        val schema = buildJsonObject {
            put("type", "object")
            put("properties", JsonObject(numberedCaptions.keys.associateWith { scoreSchema }))
            put("additionalProperties", false)
            matchLimit?.let { put("maxProperties", it) }
        }
        val scores = relevanceScoreJson(listOf(textPart(instruction)), schema) as? JsonObject
            ?: throw VlmRequestException("VLM must return a JSON object of caption relevance scores.")
        if (!numberedCaptions.keys.containsAll(scores.keys)) {
            throw VlmRequestException("VLM returned a score for an unknown caption ID.")
        }
        if (matchLimit != null && scores.size > matchLimit) {
            throw VlmRequestException("VLM returned more than $matchLimit caption matches.")
        }
        val normalizedScores = scores.mapValues { (_, value) ->
            val score = (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            if (score == null || score !in 1..100) {
                throw VlmRequestException("VLM must return integer caption relevance scores between 1 and 100.")
            }
            score / 100.0
        }
        return numberedCaptions.keys.map { normalizedScores[it] ?: 0.0 }
    }

    private fun relevanceScore(parts: List<JsonObject>): Double {
        val score = relevanceScoreJson(parts)
        val number = when (score) {
            is JsonObject -> score.takeIf { it.size == 1 }?.get("score") as? JsonPrimitive
            is JsonPrimitive -> score
            else -> null
        }
        return relevanceNumber(number)
            ?: throw VlmRequestException("VLM must return a score between 0 and 1 as a JSON number or a JSON object with a numeric score field.")
    }

    private fun relevanceNumber(number: JsonPrimitive?): Double? =
        number?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it in 0.0..1.0 }

    private fun relevanceScoreJson(parts: List<JsonObject>, schema: JsonObject? = null) =
        complete(parts, schema).let { response ->
            val choice = (response["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
            val finishReason = choice?.string("finish_reason")
            if (finishReason != null && finishReason != "stop") {
                throw VlmRequestException("VLM did not complete the relevance score (finish reason: $finishReason).")
            }
            val content = (choice?.get("message") as? JsonObject)?.string("content")?.trim()
                ?: throw VlmRequestException("VLM returned no relevance score.")
            try {
                Json.parseToJsonElement(content)
            } catch (e: IllegalArgumentException) {
                throw VlmRequestException("VLM returned an invalid relevance score.", e)
            }
        }

    private fun mediaParts(bytes: ByteArray, format: MimeType, partType: String, instruction: String): List<JsonObject> =
        listOf(textPart(instruction), mediaPart(bytes, format, partType))

    private fun textPart(instruction: String): JsonObject = buildJsonObject {
        put("type", "text")
        put("text", instruction)
    }

    private fun mediaPart(bytes: ByteArray, format: MimeType, partType: String): JsonObject {
        require(bytes.isNotEmpty()) { "VLM media is empty." }
        val url = "data:${format.mimeType};base64,${Base64.getEncoder().encodeToString(bytes)}"
        return buildJsonObject {
            put("type", partType)
            put(partType, buildJsonObject { put("url", url) })
        }
    }

    private fun complete(parts: List<JsonObject>, schema: JsonObject? = null): JsonObject {
        val body = buildJsonObject {
            put("model", model)
            put("temperature", 0)
            put("max_tokens", maxOutputTokens)
            put("messages", JsonArray(listOf(buildJsonObject {
                put("role", "user")
                put("content", JsonArray(parts))
            })))
            schema?.let { put("structured_outputs", buildJsonObject { put("json", it) }) }
            if (disableThinking) {
                put("chat_template_kwargs", buildJsonObject { put("enable_thinking", false) })
            }
        }
        val request = HttpRequest.newBuilder(endpoint)
            .header("Content-Type", "application/json")
            .timeout(timeout)
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
            .build()

        permits.acquire()
        val response = try {
            val pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
            try {
                pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                pending.cancel(true)
                throw VlmRequestException("VLM request timed out after $timeout.", e)
            } catch (e: InterruptedException) {
                pending.cancel(true)
                throw e
            } catch (e: ExecutionException) {
                throw VlmRequestException("VLM request failed.", e.cause)
            }
        } finally {
            permits.release()
        }
        if (response.statusCode() !in 200..299) {
            throw VlmRequestException("VLM returned HTTP ${response.statusCode()}.")
        }
        return try {
            Json.parseToJsonElement(response.body()) as? JsonObject
                ?: throw VlmRequestException("VLM response must be a JSON object.")
        } catch (e: IllegalArgumentException) {
            throw VlmRequestException("VLM returned malformed JSON.", e)
        }
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private companion object {
        // vLLM's HTTP listener may reject a cleartext HTTP/2 upgrade on POST.
        val http: HttpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    }
}
