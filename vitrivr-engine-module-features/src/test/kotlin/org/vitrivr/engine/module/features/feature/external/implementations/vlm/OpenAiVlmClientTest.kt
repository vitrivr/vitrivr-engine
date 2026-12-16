package org.vitrivr.engine.module.features.feature.external.implementations.vlm

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.vitrivr.engine.core.model.content.impl.memory.InMemoryImageContent
import org.vitrivr.engine.core.source.file.MimeType
import java.awt.image.BufferedImage
import java.net.InetSocketAddress
import java.time.Duration
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO

class OpenAiVlmClientTest {
    private val image = InMemoryImageContent(BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB))

    @Test
    fun sendsImageAndPromptAndReadsGenerationMetadata() {
        val body = AtomicReference<String>()
        withServer(request = { body.set(it) }) { url ->
            val client = client(url)
            val png = client.describe(image)
            val jpeg = client.describe(image.toBytes(MimeType.JPEG), MimeType.JPEG)
            assertEquals(png.text, jpeg.text)
            assertEquals("A red bicycle.", png.text)
            assertEquals("served-model", png.model)
            assertEquals("test-v1", png.promptVersion)
            assertEquals("completion-123", png.generationMetadata.getValue("responseId").jsonPrimitive.content)
            val request = Json.parseToJsonElement(body.get()).jsonObject
            assertEquals("test-model", request.getValue("model").jsonPrimitive.content)
            assertEquals("0", request.getValue("temperature").jsonPrimitive.content)
            assertEquals("64", request.getValue("max_tokens").jsonPrimitive.content)
            val parts = request.getValue("messages").jsonArray.single().jsonObject.getValue("content").jsonArray
            assertEquals("Describe this image.", parts[0].jsonObject.getValue("text").jsonPrimitive.content)
            val imageUrl = parts[1].jsonObject.getValue("image_url").jsonObject.getValue("url").jsonPrimitive.content
            assertTrue(imageUrl.startsWith("data:image/jpeg;base64,"))
            assertEquals(image.width, ImageIO.read(Base64.getDecoder().decode(imageUrl.substringAfter(',')).inputStream()).width)
        }
    }

    @Test
    fun scoresCandidateImageAgainstOriginalQuery() {
        val body = AtomicReference<String>()
        val response = """{"choices":[{"message":{"content":"0.75"},"finish_reason":"stop"}]}"""
        withServer(response = response, request = { body.set(it) }) { url ->
            val query = "a runner passing a baton"
            assertEquals(0.75, client(url).scoreImage(image.toBytes(), MimeType.PNG, query))
            val request = Json.parseToJsonElement(body.get()).jsonObject
            val parts = request.getValue("messages").jsonArray.single().jsonObject.getValue("content").jsonArray
            assertTrue(parts[0].jsonObject.getValue("text").jsonPrimitive.content.contains(query))
            val imageUrl = parts[1].jsonObject.getValue("image_url").jsonObject.getValue("url").jsonPrimitive.content
            assertTrue(imageUrl.startsWith("data:image/png;base64,"))
        }
    }

    @Test
    fun readsNumericScoreFromModelResponseObject() {
        val response = """{"choices":[{"message":{"content":"{\"score\":0.75}"},"finish_reason":"stop"}]}"""
        withServer(response = response) { url ->
            assertEquals(0.75, client(url).scoreImage(image.toBytes(), MimeType.PNG, "a runner"))
        }
    }

    @Test
    fun associatesCaptionScoresByIdAndDefaultsOmittedIdsToZero() {
        val body = AtomicReference<String>()
        val content = JsonPrimitive("""{"3":20,"1":75}""")
        val response = """{"choices":[{"message":{"content":$content},"finish_reason":"stop"}]}"""
        withServer(response = response, request = { body.set(it) }) { url ->
            val captions = listOf("A runner passing a baton.", "An empty room.", "A runner.")
            assertEquals(listOf(0.75, 0.0, 0.2), client(url).scoreCaptions(captions, "a relay race"))
            val request = Json.parseToJsonElement(body.get()).jsonObject
            val parts = request.getValue("messages").jsonArray.single().jsonObject.getValue("content").jsonArray
            val text = parts.single().jsonObject.getValue("text").jsonPrimitive.content
            assertTrue(text.contains(""""1":"A runner passing a baton.""""))
            val schema = request.getValue("structured_outputs").jsonObject.getValue("json").jsonObject
            assertEquals(setOf("1", "2", "3"), schema.getValue("properties").jsonObject.keys)
            assertEquals(JsonPrimitive(false), schema["additionalProperties"])
        }
    }

    @Test
    fun answersWithEvidenceFromTheSameShot() {
        val captions = listOf("People weave baskets in Kyoto.", "A woman weaves a basket.", "A train.")
        val content = JsonPrimitive("""{"2":{"score":58,"answer":"Kyoto"},"1":{"score":99,"answer":"Kyoto"}}""")
        withServer(response = """{"choices":[{"message":{"content":$content},"finish_reason":"stop"}]}""") { url ->
            val results = client(url).answerCaptions(captions, "In which city are they weaving baskets?")
            assertEquals(OpenAiVlmClient.CaptionAnswer(0.99, "Kyoto", captions[0]), results[0])
            assertEquals(OpenAiVlmClient.CaptionAnswer(0.58, null, captions[1]), results[1])
            assertEquals(null, results[2])
        }
    }

    @Test
    fun recoversTruncatedCaptionAnswersWithoutLosingCandidateOrder() {
        val truncated = """{"choices":[{"message":{"content":"{"},"finish_reason":"length"}]}"""
        fun completed(content: String) = """{"choices":[{"message":{"content":${JsonPrimitive(content)}},"finish_reason":"stop"}]}"""
        val replies = listOf(truncated,
            completed("""{"3":{"score":85,"answer":"Kyoto"}}"""),
            truncated, completed("""{"1":70}""")).iterator()
        val captions = listOf("A shop.", "A tree.", "A basket maker in Kyoto.", "A road.", "A basket maker.")
        withServer(reply = { replies.next() }) { url ->
            val answers = client(url).answerCaptions(captions, "Which city?")
            assertEquals(listOf(null, null, OpenAiVlmClient.CaptionAnswer(0.85, "Kyoto", captions[2]), null,
                OpenAiVlmClient.CaptionAnswer(0.7, null, captions[4])), answers)
            assertFalse(replies.hasNext())
        }
    }

    @Test
    fun independentlyChecksTheSceneAndAnswerInOneShot() {
        val caption = "A climber holds a basket. The rain cover reads SENTERLAN."
        val candidate = OpenAiVlmClient.CaptionAnswer(1.0, "Senterlan", caption)
        val replies = listOf(
            """{"sceneQuote":"","answer":""}""",
            """{"sceneQuote":"weaving a basket","answer":"Senterlan"}""",
            """{"sceneQuote":"holds a basket","answer":""}""",
            """{"sceneQuote":"holds a basket","answer":"SENTERLAN"}"""
        ).map { """{"choices":[{"message":{"content":${JsonPrimitive(it)}},"finish_reason":"stop"}]}""" }.iterator()
        withServer(reply = { replies.next() }) { url ->
            val client = client(url)
            assertEquals(null, client.reviewShot("Where is someone weaving a basket?", candidate))
            assertEquals(null, client.reviewShot("Where is someone weaving a basket?", candidate))
            assertEquals(candidate.copy(answer = null), client.reviewShot("Where is the climber?", candidate))
            assertEquals(candidate, client.reviewShot("What brand is on the basket holder's rain cover?", candidate))
        }
    }

    @Test
    fun partialTimelinePassCanKeepAClueWithoutProvidingAnAnswer() {
        val captions = listOf("A place sign reads Kyoto.", "A workshop.")
        val replies = listOf("""{"citations":[1]}""", """{"answer":"Kyoto","citations":[1,1,8]}""")
            .map { """{"choices":[{"message":{"content":${JsonPrimitive(it)}},"finish_reason":"stop"}]}""" }.iterator()
        withServer(reply = { replies.next() }) { url ->
            val client = client(url)
            val scene = "Someone weaves a basket."
            assertEquals(OpenAiVlmClient.TimelineReply("", listOf(0)), client.readTimeline("Which city?", scene, captions, true))
            assertEquals(OpenAiVlmClient.TimelineReply("Kyoto", listOf(0)), client.readTimeline("Which city?", scene, captions, false))
        }
    }

    @Test
    fun verifiesOnlyAnswersThatSupplyTheRequestedDetail() {
        val output = JsonPrimitive("""{"0":"NONE","1":"DIRECT","2":"CONTEXT","3":"CONTEXT"}""")
        withServer(response = """{"choices":[{"message":{"content":$output},"finish_reason":"stop"}]}""") { url ->
            val answers = listOf(OpenAiVlmClient.CaptionAnswer(0.9, "weaving baskets", "People are weaving baskets."),
                OpenAiVlmClient.CaptionAnswer(1.0, "Kyoto", "A basket maker at work in Kyoto."),
                OpenAiVlmClient.CaptionAnswer(1.0, "Kyoto", "A sign reads Kyoto. Later, a person weaves a basket."),
                OpenAiVlmClient.CaptionAnswer(1.0, "Kyoto", "A sign is illegible. Later, a person weaves a basket."))
            assertEquals(listOf("NONE", "DIRECT", "CONTEXT", "NONE"), client(url).supportedAnswers("Which city?", answers).map { it.name })
        }
    }

    @Test
    fun limitsFastCaptionScoringToTheStrongestMatches() {
        val body = AtomicReference<String>()
        val content = JsonPrimitive("""{"2":90}""")
        val response = """{"choices":[{"message":{"content":$content},"finish_reason":"stop"}]}"""
        withServer(response = response, request = { body.set(it) }) { url ->
            assertEquals(listOf(0.0, 0.9), client(url).scoreCaptions(listOf("A room.", "A runner."), "a race", 1))
            val request = Json.parseToJsonElement(body.get()).jsonObject
            val schema = request.getValue("structured_outputs").jsonObject.getValue("json").jsonObject
            assertEquals(JsonPrimitive(1), schema["maxProperties"])
        }
    }

    @Test
    fun rejectsInvalidCaptionBatchScores() {
        val responses = listOf(
            """{"3":100}""", """{"1":101}""", """{"1":0.5}""", """{"1":"20"}""", "[0.8]"
        )
        for (scores in responses) {
            val response = """{"choices":[{"message":{"content":${JsonPrimitive(scores)}},"finish_reason":"stop"}]}"""
            withServer(response = response) { url ->
                assertThrows(VlmRequestException::class.java) {
                    client(url).scoreCaptions(listOf("A runner.", "An empty room."), "a race")
                }
            }
        }
    }

    @Test
    fun rejectsInvalidRelevanceScores() {
        for (score in listOf("NaN", "-0.1", "1.1", "a strong match", """{"score":1.1}""", """{"score":"0.5"}""")) {
            val content = JsonPrimitive(score)
            val response = """{"choices":[{"message":{"content":$content},"finish_reason":"stop"}]}"""
            withServer(response = response) { url ->
                assertThrows(VlmRequestException::class.java) {
                    client(url).scoreImage(image.toBytes(), MimeType.PNG, "a runner")
                }
            }
        }
    }

    @Test
    fun rejectsMissingBlankMalformedAndTruncatedDescriptions() {
        val failures = listOf(
            """{"choices":[]}""",
            """{"choices":[{"message":{"content":"  "}}]}""",
            """{"choices":[{"message":{"content":123}}]}""",
            """{"choices":[{"message":{"content":"A red"},"finish_reason":"length"}]}""",
            "{"
        )
        for (response in failures) {
            withServer(response = response) { url ->
                assertThrows(VlmRequestException::class.java) { client(url).describe(image) }
            }
        }
    }

    @Test
    fun handlesHttpErrorsAndUnreachableEndpoint() {
        val closedUrl = withServer(status = 503) { url ->
            val error = assertThrows(VlmRequestException::class.java) { client(url).describe(image) }
            assertTrue(error.message.orEmpty().contains("503"))
            url
        }
        assertThrows(VlmRequestException::class.java) { client(closedUrl).describe(image) }
    }

    @Test
    fun timesOutStalledResponses() {
        withServer(request = { Thread.sleep(300) }) { url ->
            assertThrows(VlmRequestException::class.java) {
                client(url, Duration.ofMillis(50)).describe(image)
            }
        }
    }

    private fun client(url: String, timeout: Duration = Duration.ofSeconds(3)) =
        OpenAiVlmClient(url, "test-model", "Describe this image.", "test-v1", 64, timeout, 2)

    private fun <T> withServer(
        response: String = """{"id":"completion-123","model":"served-model","choices":[{"message":{"content":"  A red bicycle. "},"finish_reason":"stop"}],"usage":{"completion_tokens":5}}""",
        status: Int = 200,
        request: (String) -> Unit = {},
        reply: () -> String = { response },
        run: (String) -> T
    ): T {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            exchange.use {
                request(it.requestBody.bufferedReader().use { reader -> reader.readText() })
                val bytes = reply().toByteArray()
                it.sendResponseHeaders(status, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        server.start()
        return try {
            run("http://127.0.0.1:${server.address.port}/v1/")
        } finally {
            server.stop(0)
        }
    }
}
