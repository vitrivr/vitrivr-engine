package org.vitrivr.engine.server.api.rest.handlers

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.javalin.http.Context
import io.javalin.http.bodyAsClass
import io.javalin.openapi.*
import org.vitrivr.engine.core.config.pipeline.execution.ExecutionServer
import org.vitrivr.engine.core.model.metamodel.Schema
import org.vitrivr.engine.module.features.feature.external.implementations.vlm.VlmRequestException
import org.vitrivr.engine.query.model.api.InformationNeedDescription
import org.vitrivr.engine.query.model.api.result.QueryResult
import org.vitrivr.engine.query.parsing.QueryParser
import org.vitrivr.engine.server.api.rest.model.ErrorStatus
import org.vitrivr.engine.server.api.rest.model.ErrorStatusException
import kotlin.time.measureTime

private val logger: KLogger = KotlinLogging.logger {}

@OpenApi(
    path = "/api/{schema}/query",
    methods = [HttpMethod.POST],
    summary = "Executes a query and returns the query's results.",
    operationId = "postExecuteQuery",
    tags = ["Retrieval"],
    pathParams = [
        OpenApiParam("schema", type = String::class, description = "The name of the schema to execute a query for.", required = true)
    ],
    requestBody = OpenApiRequestBody([OpenApiContent(InformationNeedDescription::class)]),
    responses = [
        OpenApiResponse("200", [OpenApiContent(QueryResult::class)]),
        OpenApiResponse("400", [OpenApiContent(ErrorStatus::class)]),
        OpenApiResponse("501", [OpenApiContent(ErrorStatus::class)])
    ]
)
fun executeQuery(ctx: Context, schema: Schema, executor: ExecutionServer, parser: QueryParser = QueryParser(schema)) {
    val duration = measureTime {
        /* Extract information need. */
        val informationNeed = try {
            ctx.bodyAsClass<InformationNeedDescription>()
        } catch (e: Exception) {
            throw ErrorStatusException(400, "Invalid request: ${e.message}")
        }

        try {
            val operator = parser.parse(informationNeed)
            val results = executor.query(operator)
            ctx.json(QueryResult(results))
        } catch (e: IllegalArgumentException) {
            throw ErrorStatusException(400, e.message ?: "Invalid query.")
        } catch (e: VlmRequestException) {
            logger.warn { "VLM query failed for schema ${schema.name}: ${e.message}" }
            throw ErrorStatusException(502, e.message ?: "VLM question scoring failed.")
        } catch (e: UnsupportedOperationException) {
            throw ErrorStatusException(501, e.message ?: "Query operation is not supported by this backend.")
        }
    }
    logger.info { "Executing ${ctx.req().pathInfo} took $duration." }
}