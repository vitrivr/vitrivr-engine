package org.vitrivr.engine.core.config.schema

import kotlinx.serialization.Serializable

/** Query-time VLM settings for video question answering. */
@Serializable
data class QuestionAnsweringModelConfig(
    val baseUrl: String,
    val model: String,
    val requestTimeoutMs: Long = 60_000,
    val maxConcurrentRequests: Int = 2,
    val maxOutputTokens: Int = 512,
    val disableThinking: Boolean = false
)
