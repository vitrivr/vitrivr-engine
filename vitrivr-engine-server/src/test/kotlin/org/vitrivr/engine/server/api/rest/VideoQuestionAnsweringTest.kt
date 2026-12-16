package org.vitrivr.engine.server.api.rest

import com.sun.net.httpserver.HttpServer
import io.javalin.Javalin
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.vitrivr.engine.core.config.schema.QuestionAnsweringModelConfig
import org.vitrivr.engine.server.api.rest.handlers.*
import org.vitrivr.engine.server.api.rest.model.ErrorStatus
import org.vitrivr.engine.server.api.rest.model.ErrorStatusException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.LinkedBlockingQueue

class VideoQuestionAnsweringTest {
    @Test
    fun answersWithDescriptionsThumbnailsOrVideo() {
        val modelRequests = LinkedBlockingQueue<JsonArray>()
        val upstream = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        upstream.createContext("/v1/chat/completions") { exchange ->
            val payload = Json.parseToJsonElement(exchange.requestBody.bufferedReader().use { it.readText() })
            val parts = payload.jsonObject.getValue("messages").jsonArray.single().jsonObject.getValue("content").jsonArray
            modelRequests.add(parts)
            val text = parts.first().jsonObject.getValue("text").jsonPrimitive.content
            val truncated = text.contains("Always truncate") ||
                (text.contains("List every detail") && !text.contains("at most two short sentences"))
            val reply = if (truncated) {
                """{"choices":[{"message":{"content":"{\"answer\":\"A boat"},"finish_reason":"length"}]}"""
            } else {
                """{"choices":[{"message":{"content":"{\"answer\":\"A boat appears.\",\"evidenceIds\":[\"T2\",\"D2\",\"D2\",\"D999\"],\"videoOffsetsSeconds\":[2.5,99]}"},"finish_reason":"stop"}]}"""
            }.toByteArray()
            exchange.sendResponseHeaders(200, reply.size.toLong())
            exchange.responseBody.use { it.write(reply) }
        }
        upstream.start()

        val answerer = VideoQuestionAnswerer(
            QuestionAnsweringModelConfig("http://127.0.0.1:${upstream.address.port}/v1", "test-model")
        )
        val app = Javalin.create { it.jsonMapper(KotlinxJsonMapper) }
            .post("/api/test/video/qa") { executeVideoQuestionAnswering(it, mapOf("test" to answerer)) }
            .exception(ErrorStatusException::class.java) { error, ctx ->
                ctx.status(error.statusCode).json(ErrorStatus(error.message))
            }
        try {
            app.start("127.0.0.1", 0)
            val client = HttpClient.newHttpClient()
            val uri = URI.create("http://127.0.0.1:${app.port()}/api/test/video/qa")
            val descriptions = listOf(VideoDescription("A beach.", 0.0), VideoDescription("A boat.", 10.0, 15.0, "shot"))
            val request = VideoQuestionRequest("When does the boat appear?", "test", descriptions)
            val thumbnails = listOf(
                VideoThumbnail("YQ==", "image/jpeg", 1.0), VideoThumbnail("Yg==", "image/png", 12.0, "shot")
            )
            val descriptionEvidence = VideoEvidence(VideoEvidenceSource.DESCRIPTION, 10.0, 15.0, 1, "shot")

            fun send(body: VideoQuestionRequest): HttpResponse<String> = client.send(
                HttpRequest.newBuilder(uri).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.encodeToString(body))).build(),
                HttpResponse.BodyHandlers.ofString()
            )

            val descriptionsOnly = send(request)
            assertEquals(200, descriptionsOnly.statusCode(), descriptionsOnly.body())
            assertEquals(VideoQuestionAnswer("A boat appears.", listOf(descriptionEvidence)),
                Json.decodeFromString<VideoQuestionAnswer>(descriptionsOnly.body()))
            val textParts = modelRequests.remove()
            assertEquals(listOf("text"), textParts.partTypes())
            val context = textParts.single().jsonObject.getValue("text").jsonPrimitive.content
            assertTrue(context.contains("A beach.") && context.contains("A boat."))

            val withThumbnails = send(request.copy(thumbnails = thumbnails))
            assertEquals(200, withThumbnails.statusCode(), withThumbnails.body())
            val thumbnailEvidence = VideoEvidence(VideoEvidenceSource.THUMBNAIL, 12.0, inputIndex = 1, shotId = "shot")
            assertEquals(listOf(thumbnailEvidence, descriptionEvidence),
                Json.decodeFromString<VideoQuestionAnswer>(withThumbnails.body()).evidence)
            val imageParts = modelRequests.remove()
            assertEquals(listOf("text", "image_url", "image_url"), imageParts.partTypes())
            assertEquals("data:image/png;base64,Yg==", imageParts[2].jsonObject.mediaUrl("image_url"))

            val clip = QuestionVideo("Yw==", startSeconds = 10.0, durationSeconds = 5.0)
            val withVideo = send(request.copy(video = clip))
            assertEquals(200, withVideo.statusCode(), withVideo.body())
            assertEquals(listOf(descriptionEvidence, VideoEvidence(VideoEvidenceSource.VIDEO, 12.5)),
                Json.decodeFromString<VideoQuestionAnswer>(withVideo.body()).evidence)
            val videoParts = modelRequests.remove()
            assertEquals(listOf("text", "video_url"), videoParts.partTypes())
            assertEquals("data:video/mp4;base64,Yw==", videoParts[1].jsonObject.mediaUrl("video_url"))

            val retried = send(request.copy(question = "List every detail", thumbnails = thumbnails))
            assertEquals(200, retried.statusCode(), retried.body())
            assertEquals(listOf(thumbnailEvidence, descriptionEvidence),
                Json.decodeFromString<VideoQuestionAnswer>(retried.body()).evidence)
            val firstAttempt = modelRequests.remove()
            val secondAttempt = modelRequests.remove()
            assertEquals(firstAttempt.drop(1), secondAttempt.drop(1))
            val retryText = secondAttempt.first().jsonObject.getValue("text").jsonPrimitive.content
            assertTrue(retryText.contains("at most two short sentences"))
            assertTrue(retryText.contains("List every detail") && retryText.contains("A boat."))

            val truncated = send(request.copy(question = "Always truncate"))
            assertEquals(502, truncated.statusCode())
            assertTrue(truncated.body().contains("512-token output limit after a concise retry"))
            assertEquals(2, modelRequests.size)
            modelRequests.clear()

            assertEquals(400, send(request.copy(video = clip, thumbnails = thumbnails)).statusCode())
            assertEquals(400, send(request.copy(video = clip.copy(base64 = "!"))).statusCode())
            assertTrue(modelRequests.isEmpty())
        } finally {
            app.stop()
            upstream.stop(0)
        }
    }

    private fun JsonArray.partTypes() = map { it.jsonObject.getValue("type").jsonPrimitive.content }

    private fun JsonObject.mediaUrl(type: String) = getValue(type).jsonObject.getValue("url").jsonPrimitive.content
}
