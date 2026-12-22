package ceui.pixiv.nana7mi.session

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.Collections
import java.util.Locale
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Immutable HTTP request handed to [PixShaftHttpTransport].
 *
 * [toString] redacts header values and body bytes so credentials and tokens never leak into logs.
 */
public class PixShaftHttpRequest private constructor(
    public val method: String,
    public val url: String,
    public val headers: Map<String, String>,
    private val bodyBytes: ByteArray?,
    public val contentType: String?,
) {
    /** Returns a defensive copy of the request body bytes, or `null` when absent. */
    public fun bodyBytes(): ByteArray? = bodyBytes?.copyOf()

    /** Returns the request body decoded as UTF-8, or `null` when absent. */
    public fun bodyText(): String? = bodyBytes?.toString(Charsets.UTF_8)

    override fun toString(): String =
        "PixShaftHttpRequest(method=$method, url=$url, headers=${headers.keys}, bodyBytes=${bodyBytes?.size ?: 0})"

    @Nana7miDsl
    public class Builder {
        public var method: String = "POST"
        public var url: String = ""
        public var contentType: String? = null
        private val headers: LinkedHashMap<String, String> = LinkedHashMap()
        private var bodyBytes: ByteArray? = null

        public fun method(method: String): Builder = apply { this.method = method }
        public fun url(url: String): Builder = apply { this.url = url }
        public fun contentType(contentType: String?): Builder = apply { this.contentType = contentType }
        public fun header(name: String, value: String): Builder = apply { headers[name] = value }
        public fun headers(map: Map<String, String>): Builder = apply { headers.putAll(map) }
        public fun body(bytes: ByteArray?): Builder = apply { this.bodyBytes = bytes?.copyOf() }
        public fun body(text: String, contentType: String = "application/json; charset=utf-8"): Builder = apply {
            this.bodyBytes = text.toByteArray(Charsets.UTF_8)
            this.contentType = contentType
        }

        public fun build(): PixShaftHttpRequest {
            require(method.isNotBlank()) { "method must not be blank" }
            require(url.isNotBlank()) { "url must not be blank" }
            return PixShaftHttpRequest(
                method = method.trim().uppercase(Locale.ROOT),
                url = url.trim(),
                headers = Collections.unmodifiableMap(LinkedHashMap(headers)),
                bodyBytes = bodyBytes?.copyOf(),
                contentType = contentType,
            )
        }
    }

    public companion object {
        @JvmStatic
        public fun builder(): Builder = Builder()

        public inline fun create(block: Builder.() -> Unit): PixShaftHttpRequest =
            Builder().apply(block).build()
    }
}

/**
 * Immutable HTTP response returned by [PixShaftHttpTransport].
 *
 * [toString] omits the body payload so borrowed tokens cannot leak into diagnostic strings.
 */
public class PixShaftHttpResponse @JvmOverloads public constructor(
    public val statusCode: Int,
    public val body: String,
    headers: Map<String, String> = emptyMap(),
) {
    public val headers: Map<String, String> = Collections.unmodifiableMap(LinkedHashMap(headers))

    /** `true` when [statusCode] is in `200..299`. */
    public val isSuccessful: Boolean
        get() = statusCode in 200..299

    /** Case-insensitive header lookup. */
    public fun header(name: String): String? {
        headers[name]?.let { return it }
        for ((k, v) in headers) {
            if (k.equals(name, ignoreCase = true)) return v
        }
        return null
    }

    override fun toString(): String =
        "PixShaftHttpResponse(statusCode=$statusCode, bodyLength=${body.length})"
}

/**
 * Pluggable HTTP transport used by [PixShaftBorrowClient] and [PixivOAuthTokenRefresher].
 *
 * Ships with a zero-dependency [HttpURLConnection] [default] implementation that works out of the
 * box on JVM 11+ and Android API 21+, while allowing apps with custom OkHttp/Ktor stacks, proxies,
 * or SNI bypass interceptors to supply their own transport in a few lines.
 */
public fun interface PixShaftHttpTransport {
    @Throws(IOException::class)
    public suspend fun execute(request: PixShaftHttpRequest): PixShaftHttpResponse

    public companion object {
        public const val DEFAULT_CONNECT_TIMEOUT_MS: Int = 15_000
        public const val DEFAULT_READ_TIMEOUT_MS: Int = 15_000
        public const val DEFAULT_MAX_RESPONSE_BYTES: Int = 8 * 1024 * 1024

        /**
         * Creates a pure-JVM [HttpURLConnection]-backed transport requiring zero extra libraries.
         */
        @JvmStatic
        @JvmOverloads
        public fun default(
            connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
            readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
            maxResponseBytes: Int = DEFAULT_MAX_RESPONSE_BYTES,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): PixShaftHttpTransport {
            require(connectTimeoutMs > 0) { "connectTimeoutMs must be positive" }
            require(readTimeoutMs > 0) { "readTimeoutMs must be positive" }
            require(maxResponseBytes > 0) { "maxResponseBytes must be positive" }
            return HttpUrlConnectionTransport(
                connectTimeoutMs = connectTimeoutMs,
                readTimeoutMs = readTimeoutMs,
                maxResponseBytes = maxResponseBytes,
                ioDispatcher = ioDispatcher,
            )
        }
    }
}

private class HttpUrlConnectionTransport(
    private val connectTimeoutMs: Int,
    private val readTimeoutMs: Int,
    private val maxResponseBytes: Int,
    private val ioDispatcher: CoroutineDispatcher,
) : PixShaftHttpTransport {

    override suspend fun execute(request: PixShaftHttpRequest): PixShaftHttpResponse =
        withContext(ioDispatcher) {
            coroutineContext.ensureActive()
            val url = try {
                URI.create(request.url).toURL()
            } catch (e: Exception) {
                throw IOException("Invalid URL: ${request.url}", e)
            }
            val connection = (url.openConnection() as? HttpURLConnection)
                ?: throw IOException("Unsupported URL scheme: ${request.url}")
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation {
                    try {
                        connection.disconnect()
                    } catch (_: Throwable) {
                        // Best-effort abort on coroutine cancellation.
                    }
                }
                if (!cont.isActive) {
                    try {
                        connection.disconnect()
                    } catch (_: Throwable) {
                        // Ignore close errors.
                    }
                    return@suspendCancellableCoroutine
                }
                try {
                    connection.requestMethod = request.method
                    connection.connectTimeout = connectTimeoutMs
                    connection.readTimeout = readTimeoutMs
                    connection.useCaches = false
                    connection.instanceFollowRedirects = false
                    for ((name, value) in request.headers) {
                        connection.setRequestProperty(name, value)
                    }
                    val body = request.bodyBytes()
                    if (body != null) {
                        request.contentType?.let { connection.setRequestProperty("Content-Type", it) }
                        connection.setRequestProperty("Content-Length", body.size.toString())
                        connection.doOutput = true
                        connection.outputStream.use { out ->
                            out.write(body)
                            out.flush()
                        }
                    }
                    val status = connection.responseCode
                    val stream = if (status in 200..299) {
                        connection.inputStream
                    } else {
                        connection.errorStream
                    }
                    val responseBody = if (stream != null) {
                        stream.use { readBoundedUtf8(it, maxResponseBytes) }
                    } else {
                        ""
                    }
                    val responseHeaders = LinkedHashMap<String, String>()
                    for ((name, values) in connection.headerFields) {
                        if (name != null && !values.isNullOrEmpty()) {
                            responseHeaders[name] = values.joinToString(", ")
                        }
                    }
                    if (cont.isActive) {
                        cont.resume(PixShaftHttpResponse(status, responseBody, responseHeaders))
                    }
                } catch (io: IOException) {
                    if (cont.isActive) cont.resumeWithException(io)
                } catch (t: Throwable) {
                    if (cont.isActive) cont.resumeWithException(IOException(t.message ?: "HTTP request failed", t))
                } finally {
                    try {
                        connection.disconnect()
                    } catch (_: Throwable) {
                        // Ignore close errors.
                    }
                }
            }
        }

    private fun readBoundedUtf8(input: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read == -1) break
            total += read
            if (total > maxBytes) {
                throw IOException("HTTP response body exceeded $maxBytes bytes")
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray().toString(Charsets.UTF_8)
    }
}
