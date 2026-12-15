package moe.bitt.reels.api.service

import io.bitnik212.instagram.reels.api.MediaInfoClient
import io.bitnik212.instagram.reels.api.ShortcodeMedia
import io.bitnik212.instagram.reels.api.utils.InstagramApiParamsService
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.logging.Logging
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLProtocol
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.jvm.javaio.toInputStream
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import moe.bitt.getKtorLogLevel
import org.koin.java.KoinJavaComponent.inject
import moe.bitt.reels.api.S3Client
import moe.bitt.reels.api.reelVideoS3Key
import moe.bitt.reels.api.resolveMediaId
import okhttp3.Authenticator
import okhttp3.Credentials
import okhttp3.Request
import okhttp3.Response
import java.io.Closeable
import java.io.File
import java.net.Proxy
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

const val URL_SIGNATURE_EXPIRED_MARKER = "URL signature expired"
private const val SMALL_RESPONSE_INSPECT_BYTES = 1024
private const val ERROR_SNIPPET_MAX_BYTES = 4096
private const val VIDEO_CONTENT_TYPE = "video/mp4"

internal fun isUrlSignatureExpiredBody(body: String?): Boolean =
    body?.contains(URL_SIGNATURE_EXPIRED_MARKER, ignoreCase = true) == true

internal fun isNonVideoContentType(contentType: String?): Boolean {
    val normalized = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
    if (normalized.isEmpty()) return false
    return normalized.startsWith("text/") ||
        normalized == "application/json" ||
        normalized == "application/xml" ||
        normalized == "application/xhtml+xml"
}

internal suspend fun ByteReadChannel.readUpTo(maxBytes: Int): ByteArray {
    if (maxBytes <= 0) return ByteArray(0)
    val buffer = ByteArray(maxBytes)
    var total = 0
    while (total < maxBytes) {
        val read = readAvailable(buffer, total, maxBytes - total)
        if (read <= 0) break
        total += read
    }
    return if (total == maxBytes) buffer else buffer.copyOf(total)
}

sealed interface VideoUrlCheckResult {
    data object Valid : VideoUrlCheckResult
    data object UrlSignatureExpired : VideoUrlCheckResult
    data class UnreachableOrInvalid(val reason: String, val permanent: Boolean = false) : VideoUrlCheckResult
}

sealed interface DownloadResult {
    data class Success(val videoUrl: String) : DownloadResult
    data object UrlSignatureExpired : DownloadResult
    data class Failed(val reason: String) : DownloadResult
}


class ReelService(
    rotatingProxies: Map<Proxy, String> = emptyMap(),
    private val infoFetcher: (suspend (String) -> ShortcodeMedia?)? = null,
    private val videoUploader: (suspend (ByteReadChannel, Long?, String, String) -> String?)? = null
) : Closeable {

    val s3Client by inject<S3Client>(S3Client::class.java)
    private val hasRotatingProxies: Boolean = rotatingProxies.isNotEmpty()
    private val probeClient: HttpClient = createProbeClient()

    private fun createProbeClient(): HttpClient {
        return HttpClient(OkHttp) {
            install(Logging) {
                level = getKtorLogLevel()
            }

            engine {
                config {
                    connectTimeout(10, TimeUnit.SECONDS)
                    readTimeout(10, TimeUnit.SECONDS)
                    followRedirects(true)
                }
            }
        }
    }

    private fun createClient(proxy: Proxy?, login: String? = null, password: String? = null): HttpClient {
        return HttpClient(OkHttp) {

            install(ContentNegotiation) {
                json(
                    Json {
                        ignoreUnknownKeys = true
                        prettyPrint = true
                    }
                )
            }

            install(Logging) {
                level = getKtorLogLevel()
            }

            engine {
                if (proxy != null) {
                    this.proxy = proxy

                    config {
                        proxyAuthenticator(object : Authenticator {
                            override fun authenticate(route: okhttp3.Route?, response: Response): Request? {
                                if (login == null || password == null) return response.request.newBuilder().build()
                                val credential = Credentials.basic(login, password)

                                // Avoid infinite auth loops
                                if (response.request.header("Proxy-Authorization") != null) return null

                                return response.request.newBuilder()
                                    .header("Proxy-Authorization", credential)
                                    .build()
                            }
                        })
                    }
                }
            }


            defaultRequest {
                url {
                    host = "www.instagram.com"
                    protocol = URLProtocol.HTTPS
                }
                MediaInfoClient.DEFAULT_HEADERS.map { (headerName, headerValue) ->
                    when(headerName) {
                        "host" -> null
                        else -> header(headerName, headerValue)
                    }
                }
            }
        }
    }

    // Build clients for rotation. If rotatingProxies provided, use them; otherwise fall back to single client with socksProxy (if any)
    private val clients: List<HttpClient> = when {
        rotatingProxies.isNotEmpty() -> rotatingProxies.map { (rotatingProxy, authString) ->
            var (login, password) = authString.split(":")
            password = password.split('@').first()
            createClient(rotatingProxy, login, password)
        }
        else -> {
            listOf(createClient(null))
        }
    }

    private val rrIndex = AtomicInteger(0)

    private fun nextClient(): HttpClient {
        val list = clients
        if (list.size == 1) return list[0]
        val i = rrIndex.getAndUpdate { curr ->
            val next = curr + 1
            if (next >= list.size) 0 else next
        }
        return list[i % list.size]
    }

    suspend fun info(reelId: String): ShortcodeMedia? {
        if (infoFetcher != null) {
            return infoFetcher.invoke(reelId)
        }
        val client = nextClient()
        val instagramAPI = MediaInfoClient(
            client = client,
            apiParams = InstagramApiParamsService(client)
        )
        return instagramAPI.info(reelId)
    }

    private fun isInstagramCdnUrl(url: String): Boolean {
        val host = try {
            URI(url).host?.lowercase()
        } catch (_: Exception) {
            null
        } ?: return false

        return host == "instagram.com" ||
            host.endsWith(".instagram.com") ||
            host.endsWith(".cdninstagram.com") ||
            host.endsWith(".fbcdn.net")
    }

    private suspend fun readBytesUpToAndCancel(channel: ByteReadChannel, maxBytes: Int): ByteArray =
        try {
            channel.readUpTo(maxBytes)
        } finally {
            channel.cancel()
        }

    suspend fun probeVideoUrl(videoUrl: String): VideoUrlCheckResult {
        if (videoUrl.isBlank()) {
            return VideoUrlCheckResult.UnreachableOrInvalid("Blank video URL", permanent = true)
        }

        val client = if (hasRotatingProxies && isInstagramCdnUrl(videoUrl)) nextClient() else probeClient

        return try {
            client.prepareGet(videoUrl) {
                header(HttpHeaders.Range, "bytes=0-1023")
            }.execute { response ->
                val previewBytes = readBytesUpToAndCancel(response.bodyAsChannel(), SMALL_RESPONSE_INSPECT_BYTES)
                if (isUrlSignatureExpiredBody(previewBytes.toString(Charsets.UTF_8))) {
                    return@execute VideoUrlCheckResult.UrlSignatureExpired
                }

                val status = response.status
                if (status != HttpStatusCode.OK && status != HttpStatusCode.PartialContent) {
                    val permanent = status == HttpStatusCode.NotFound ||
                        status == HttpStatusCode.Gone ||
                        status == HttpStatusCode.RequestedRangeNotSatisfiable ||
                        status == HttpStatusCode.Forbidden
                    return@execute VideoUrlCheckResult.UnreachableOrInvalid(
                        reason = "HTTP ${status.value}",
                        permanent = permanent
                    )
                }

                val contentType = response.headers[HttpHeaders.ContentType]
                if (isNonVideoContentType(contentType)) {
                    return@execute VideoUrlCheckResult.UnreachableOrInvalid(
                        reason = "Non-video content type: $contentType",
                        permanent = true
                    )
                }

                val contentLengthHeader = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                if (previewBytes.isEmpty() || contentLengthHeader == 0L) {
                    return@execute VideoUrlCheckResult.UnreachableOrInvalid(
                        reason = "Empty video payload",
                        permanent = true
                    )
                }

                VideoUrlCheckResult.Valid
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            VideoUrlCheckResult.UnreachableOrInvalid(
                reason = "Probe error: ${e.message ?: e::class.simpleName}",
                permanent = false
            )
        }
    }

    private fun ShortcodeMedia.resolveVideoSourceUrl(): String? =
        videoVersions?.firstOrNull { !it.url.isNullOrBlank() }?.url ?: videoUrl?.takeIf { it.isNotBlank() }

    private suspend fun uploadVideoStream(
        channel: ByteReadChannel,
        contentLength: Long?,
        key: String,
        contentType: String
    ): String? {
        if (videoUploader != null) {
            return videoUploader.invoke(channel, contentLength, key, contentType)
        }
        val length = contentLength ?: return null
        return withContext(Dispatchers.IO) {
            s3Client.putChannel(
                channel = channel,
                contentLength = length,
                key = key,
                contentType = contentType
            )
        }
    }

    private suspend fun spoolChunkedVideoToS3(channel: ByteReadChannel, key: String): DownloadResult {
        return withContext(Dispatchers.IO) {
            val tempFile = File.createTempFile("reel-", ".mp4")
            try {
                channel.toInputStream().use { input ->
                    tempFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                val fileLength = tempFile.length()
                when {
                    fileLength == 0L -> DownloadResult.Failed("Empty chunked video response")
                    fileLength <= SMALL_RESPONSE_INSPECT_BYTES &&
                        isUrlSignatureExpiredBody(tempFile.readText(Charsets.UTF_8)) ->
                        DownloadResult.UrlSignatureExpired
                    else -> DownloadResult.Success(s3Client.putFile(tempFile, key, VIDEO_CONTENT_TYPE))
                }
            } finally {
                tempFile.delete()
            }
        }
    }

    suspend fun downloadFromMedia(
        media: ShortcodeMedia,
        mediaId: String? = null,
        fallbackReelId: String
    ): DownloadResult {
        val videoUrl = media.resolveVideoSourceUrl()
            ?: return DownloadResult.Failed("No video URL in metadata")
        val storageId = mediaId?.takeIf { it.isNotBlank() } ?: media.resolveMediaId(fallback = fallbackReelId)
        val key = reelVideoS3Key(storageId)

        return try {
            nextClient().prepareGet(videoUrl).execute { response ->
                val status = response.status
                if (status != HttpStatusCode.OK) {
                    val snippet = readBytesUpToAndCancel(response.bodyAsChannel(), ERROR_SNIPPET_MAX_BYTES)
                        .toString(Charsets.UTF_8)
                    return@execute if (isUrlSignatureExpiredBody(snippet)) {
                        DownloadResult.UrlSignatureExpired
                    } else {
                        DownloadResult.Failed("HTTP ${status.value}: ${snippet.take(200)}")
                    }
                }

                val contentType = response.headers[HttpHeaders.ContentType]
                if (isNonVideoContentType(contentType)) {
                    val snippet = readBytesUpToAndCancel(response.bodyAsChannel(), ERROR_SNIPPET_MAX_BYTES)
                        .toString(Charsets.UTF_8)
                    return@execute if (isUrlSignatureExpiredBody(snippet)) {
                        DownloadResult.UrlSignatureExpired
                    } else {
                        DownloadResult.Failed("Non-video content type: $contentType")
                    }
                }

                val channel = response.bodyAsChannel()
                val contentLength = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()

                if (contentLength != null) {
                    if (contentLength <= 0L) {
                        channel.cancel()
                        return@execute DownloadResult.Failed("Empty video response")
                    }

                    if (contentLength <= SMALL_RESPONSE_INSPECT_BYTES) {
                        val bytes = readBytesUpToAndCancel(channel, SMALL_RESPONSE_INSPECT_BYTES)
                        if (bytes.isEmpty()) {
                            return@execute DownloadResult.Failed("Empty video response")
                        }
                        if (isUrlSignatureExpiredBody(bytes.toString(Charsets.UTF_8))) {
                            return@execute DownloadResult.UrlSignatureExpired
                        }
                        val uploadedUrl = uploadVideoStream(
                            channel = ByteReadChannel(bytes),
                            contentLength = bytes.size.toLong(),
                            key = key,
                            contentType = VIDEO_CONTENT_TYPE
                        ) ?: return@execute DownloadResult.Failed("Video upload returned null URL")
                        return@execute DownloadResult.Success(uploadedUrl)
                    }

                    val uploadedUrl = uploadVideoStream(
                        channel = channel,
                        contentLength = contentLength,
                        key = key,
                        contentType = VIDEO_CONTENT_TYPE
                    ) ?: return@execute DownloadResult.Failed("Video upload returned null URL")
                    return@execute DownloadResult.Success(uploadedUrl)
                }

                if (videoUploader != null) {
                    val uploadedUrl = videoUploader.invoke(channel, null, key, VIDEO_CONTENT_TYPE)
                        ?: return@execute DownloadResult.Failed("Video upload returned null URL")
                    return@execute DownloadResult.Success(uploadedUrl)
                }

                spoolChunkedVideoToS3(channel = channel, key = key)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            DownloadResult.Failed("Download error: ${e.message ?: e::class.simpleName}")
        }
    }

    suspend fun download(reelId: String, mediaId: String? = null): String? {
        val media = info(reelId) ?: return null
        return (downloadFromMedia(media = media, mediaId = mediaId, fallbackReelId = reelId) as? DownloadResult.Success)?.videoUrl
    }

    override fun close() {
        probeClient.close()
        clients.forEach { it.close() }
    }

}
