@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.nuvio.app.features.livetv.sports

// Nuvio iOS Sports feed reader: plain JSON GETs for the Sports hub.
import com.nuvio.app.core.network.readBoundedResponseBody
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.contentLength
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSString
import platform.Foundation.create
import platform.Foundation.precomposedStringWithCanonicalMapping

internal actual object SportsPlatform {
    private const val MAX_RESPONSE_BYTES = 64 * 1024 * 1024

    private val http: HttpClient by lazy {
        HttpClient(Darwin) {
            followRedirects = true
            expectSuccess = false
            install(HttpTimeout) {
                connectTimeoutMillis = 20_000
                requestTimeoutMillis = 45_000
                socketTimeoutMillis = 45_000
            }
        }
    }

    actual suspend fun get(url: String, headers: Map<String, String>): String =
        http.prepareGet(url) {
            headers.forEach { (key, value) -> header(key, value) }
            header(HttpHeaders.Accept, "application/json, text/plain, */*")
            timeout {
                requestTimeoutMillis = 45_000
                connectTimeoutMillis = 20_000
                socketTimeoutMillis = 45_000
            }
        }.execute { response ->
            val status = response.status.value
            if (status !in 200..299) throw IllegalStateException("HTTP $status")
            readBoundedResponseBody(response.bodyAsChannel(), response.contentLength(), MAX_RESPONSE_BYTES)
        }

    actual fun countryCode(): String = ""
    actual fun languageCode(): String = "en"
    actual fun pause(ms: Long) = Unit

    actual fun composeUnicode(text: String): String =
        NSString.create(string = text).precomposedStringWithCanonicalMapping

    actual fun foldAccents(text: String): String = SportsAccents.fold(text)
}
