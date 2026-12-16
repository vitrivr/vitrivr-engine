package org.vitrivr.engine.server.api.rest

import io.javalin.apibuilder.ApiBuilder.*
import org.vitrivr.engine.core.config.pipeline.execution.ExecutionServer
import org.vitrivr.engine.core.config.schema.SchemaConfig
import org.vitrivr.engine.core.model.metamodel.Schema
import org.vitrivr.engine.core.model.metamodel.SchemaManager
import org.vitrivr.engine.server.api.rest.handlers.*
import org.vitrivr.engine.query.parsing.QueryParser
import org.vitrivr.engine.server.config.ApiConfig


/**
 * Configures all the API routes.
 *
 * @param config The [ApiConfig] used for persistence.
 * @param manager The [SchemaManager] used for persistence.
 */
fun configureApiRoutes(
    config: ApiConfig, manager: SchemaManager, executor: ExecutionServer,
    schemas: Map<String, SchemaConfig> = emptyMap()
) {
    path("api") {
        /* Add global routes (non-schema specific). */
        path("schema") {
            get("list") { ctx -> listSchemas(ctx, manager) }
        }

        /* Add global routes (module specific). */
        if (config.retrieval) {
            /* TODO: Retrieval-only, global routes. */
        }
        if (config.index) {
            /* TODO: Index-only, global routes. */
        }

        /* Add schema specific routes. */
        for (schema in manager.listSchemas()) {
            path(schema.name) {
                if (config.index) {
                    path("index") { // This is a more specific path, hence it has to be registered earlier
                        get("{jobId}") { ctx -> executeIngestStatus(ctx, executor) }
                    }
                    post("index") { ctx -> executeIngest(ctx, schema, executor) }
                }

                if (config.retrieval) {
                    val rerankers = schemas[schema.name]?.rerankingModels.orEmpty()
                        .mapValues { FrameReranker(it.value) }
                    val videoQuestionAnswerers = schemas[schema.name]?.questionAnsweringModels.orEmpty()
                        .mapValues { VideoQuestionAnswerer(it.value) }
                    val parser = QueryParser(schema, mapOf(
                        "CaptionQuestion" to CaptionQuestionFactory(rerankers, videoQuestionAnswerers),
                        "QuestionCandidates" to QuestionCandidatesFactory(rerankers)
                    ))
                    post("query") { ctx -> executeQuery(ctx, schema, executor, parser) }
                    post("query/rerank") { ctx -> executeRerankedQuery(ctx, schema, executor, rerankers, parser) }
                    post("video/qa") { ctx -> executeVideoQuestionAnswering(ctx, videoQuestionAnswerers) }
                    configureFederationRoutes(schema)
                }

                if (config.export) {

                        get(FETCH_ROUTE_FROM_SCHEMA) { ctx ->
                            fetchExportData(ctx, schema)
                        }
                }
            }
        }
    }
}

/** Registered only when retrieval endpoints are enabled. */
fun configureFederationRoutes(schema: Schema) {
    path("federation") {
        post("lookup") { ctx -> federationLookup(ctx, schema) }
        post("features") { ctx -> federationFeatures(ctx, schema) }
    }
}
