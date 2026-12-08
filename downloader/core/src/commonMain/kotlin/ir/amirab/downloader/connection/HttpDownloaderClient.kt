package ir.amirab.downloader.connection

import ir.amirab.downloader.connection.response.HttpResponseInfo
import ir.amirab.downloader.downloaditem.http.CompletionAckValidator
import ir.amirab.downloader.downloaditem.http.IHttpBasedDownloadCredentials
import ir.amirab.downloader.downloaditem.http.IHttpDownloadCredentials
import ir.amirab.downloader.utils.ExceptionUtils
import ir.amirab.downloader.utils.throwIf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

abstract class HttpDownloaderClient {
    /**
     * these headers will be placed at first and maybe overridden by another header
     */
    fun defaultHeadersInFirst() = linkedMapOf<String, String>(
        //empty for now!
    )

    /**
     * these headers will be added after others so they override existing headers
     */
    fun defaultHeadersInLast() = linkedMapOf(
        "accept-encoding" to "identity",
    )


    protected abstract suspend fun actualHead(
        credentials: IHttpDownloadCredentials,
        start: Long?,
        end: Long?,
    ): HttpResponseInfo

    protected abstract suspend fun actualConnect(
        credentials: IHttpBasedDownloadCredentials,
        start: Long?,
        end: Long?,
    ): Connection<HttpResponseInfo>

    suspend fun head(
        credentials: IHttpDownloadCredentials,
        start: Long?,
        end: Long?,
    ): HttpResponseInfo {
        return usingNetwork {
            actualHead(credentials, start, end)
        }
    }

    suspend fun connect(
        credentials: IHttpBasedDownloadCredentials,
        start: Long?,
        end: Long?,
    ): Connection<HttpResponseInfo> {
        return usingNetwork {
            actualConnect(credentials, start, end)
        }
    }

    open suspend fun postJson(
        url: String,
        jsonBody: String,
        headers: Map<String, String> = emptyMap(),
    ): Int {
        throw UnsupportedOperationException("postJson is not implemented by ${this::class.simpleName}")
    }

    suspend fun test(credentials: IHttpDownloadCredentials): HttpResponseInfo {
        if (!shouldRetryInitialPropagation(credentials.link)) {
            return probeOnce(credentials)
        }
        val delays = initialPropagationBackoffMs
        for (attempt in 0..delays.size) {
            try {
                val response = probeOnce(credentials)
                if (attempt < delays.size && isRetryablePropagationStatus(response.statusCode)) {
                    delay(delays[attempt])
                    continue
                }
                return response
            } catch (e: Exception) {
                e.throwIf { ExceptionUtils.isNormalCancellation(e) }
                if (attempt < delays.size && isRetryablePropagationException(e)) {
                    delay(delays[attempt])
                    continue
                }
                throw e
            }
        }
        return probeOnce(credentials)
    }

    private suspend fun probeOnce(credentials: IHttpDownloadCredentials): HttpResponseInfo {
        try {
            val rangeStart = 0L
            val rangeEnd = 255L
            val rangeLength = rangeEnd - rangeStart + 1 // 256
            val response = head(credentials, rangeStart, rangeEnd)

            if (response.isSuccessFul && response.totalLength != rangeLength) {
                return response
            }
        } catch (e: Exception) {
            e.throwIf { ExceptionUtils.isNormalCancellation(e) }
            // some servers may reset the connection (ECONNRESET) if we ask for bytes=0-255
            // so we don't provide resume support for them
        }
        // server may return un-standard response we use headless (without resuming support)
        return head(credentials, null, null)
    }

    private suspend fun <T> usingNetwork(block: suspend () -> T): T {
        return withContext(Dispatchers.IO) {
            block()
        }
    }

    companion object {
        private val RETRYABLE_PROPAGATION_STATUSES = setOf(404, 502, 503, 504)

        @Volatile
        internal var initialPropagationBackoffMs: LongArray = longArrayOf(400L, 800L, 1200L, 1600L)

        @Volatile
        internal var allowLoopbackHttpPropagationRetryForTests: Boolean = false

        internal fun shouldRetryInitialPropagation(url: String): Boolean {
            val parsed = url.toHttpUrlOrNull() ?: return false
            if (parsed.scheme == "https") {
                return true
            }
            if (
                parsed.scheme == "http" &&
                (allowLoopbackHttpPropagationRetryForTests || CompletionAckValidator.allowLoopbackHttpForTests)
            ) {
                val host = parsed.host
                return host == "127.0.0.1" ||
                    host.equals("localhost", ignoreCase = true) ||
                    host == "::1" ||
                    host == "[::1]"
            }
            return false
        }

        internal fun isRetryablePropagationStatus(statusCode: Int): Boolean {
            return statusCode in RETRYABLE_PROPAGATION_STATUSES
        }

        internal fun isRetryablePropagationException(e: Exception): Boolean {
            if (ExceptionUtils.isNormalCancellation(e)) return false
            if (e is SSLException || e is UnknownHostException) return false
            return e is IOException
        }

        fun createRangeHeader(start: Long, end: Long?) = "Range" to "bytes=$start-${end ?: ""}"
        fun getDefaultUserAgent(): String = UserAgent.getDefault()
    }
}

