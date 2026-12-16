package org.vitrivr.engine.core.config.schema

import kotlinx.serialization.Serializable

/** Query-time VLM and keyframe resolver settings for a schema. */
@Serializable
data class RerankingModelConfig(
    val baseUrl: String,
    val model: String,
    val resolver: String = "thumbnails",
    val requestTimeoutMs: Long = 15_000,
    val maxConcurrentRequests: Int = 2,
    val disableThinking: Boolean = false,
    val captionField: String? = null,
    val additionalResolvers: List<String> = emptyList()
)
