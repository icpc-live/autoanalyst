package org.icpclive.autoanalyst.client

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.appendPathSegments
import io.ktor.http.takeFrom
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.model.ApiError
import org.icpclive.autoanalyst.model.ContestStatus
import java.io.IOException

class ApiException(val status: Int, val error: ApiError?) : Exception("AutoAnalyst HTTP $status")

class AutoAnalystClient(baseUrl: String) : AutoCloseable {
    private val base = Url(baseUrl)
    private val http = HttpClient(CIO) {
        followRedirects = false
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true })
        }
        install(HttpRequestRetry) {
            maxRetries = 2
            retryIf { request, response ->
                request.method == HttpMethod.Get && response.status.value in 502..504
            }
            retryOnExceptionIf { request, cause -> request.method == HttpMethod.Get && cause is IOException }
            exponentialDelay()
        }
        install(HttpTimeout) {
            connectTimeoutMillis = 3_000
            requestTimeoutMillis = 10_000
            socketTimeoutMillis = 10_000
        }
    }

    suspend fun contestStatus(contestId: String): ContestStatus {
        val response = http.get {
            url {
                takeFrom(base)
                appendPathSegments("api", "v1", "contests", contestId, "status", encodeSlash = true)
            }
        }
        return when (response.status) {
            HttpStatusCode.OK -> response.body()
            HttpStatusCode.NotFound -> throw ApiException(404, response.body<ApiError>())
            else -> throw ApiException(response.status.value, null)
        }
    }

    override fun close() = http.close()
}
