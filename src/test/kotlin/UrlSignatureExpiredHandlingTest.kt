package moe.bitt

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.bitnik212.instagram.reels.api.ShortcodeMedia
import io.bitnik212.instagram.reels.api.VideoVersion
import io.ktor.utils.io.toByteArray
import kotlinx.coroutines.runBlocking
import moe.bitt.reels.api.service.DownloadResult
import moe.bitt.reels.api.service.ReelPostVideoResolver
import moe.bitt.reels.api.service.ReelService
import moe.bitt.reels.api.service.ResolvedReel
import moe.bitt.reels.api.service.VideoUrlCheckResult
import java.io.IOException
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UrlSignatureExpiredHandlingTest {

    private fun withHttpServer(
        handler: (HttpExchange) -> Unit,
        block: suspend (baseUrl: String) -> Unit
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            try {
                handler(exchange)
            } catch (_: IOException) {
                // Client cancelled stream early (expected on bounded probe reads)
            } finally {
                exchange.close()
            }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            runBlocking { block(baseUrl) }
        } finally {
            server.stop(0)
        }
    }

    private fun mediaWithVideo(
        shortcode: String = "DgswntrqgO4",
        pk: String? = "3925264356464709008",
        videoUrl: String? = null
    ): ShortcodeMedia = ShortcodeMedia(
        typename = "XDTMediaDict",
        code = shortcode,
        pk = pk,
        id = pk?.let { "${it}_46745471350" },
        videoVersions = videoUrl?.let { listOf(VideoVersion(type = 101, url = it)) }
    )

    private fun sendFixedBytes(
        exchange: HttpExchange,
        status: Int,
        contentType: String?,
        body: ByteArray
    ) {
        if (contentType != null) {
            exchange.responseHeaders.set("Content-Type", contentType)
        }
        if (body.isEmpty()) {
            exchange.responseHeaders.set("Content-Length", "0")
            exchange.sendResponseHeaders(status, -1L)
        } else {
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
    }

    @Test
    fun `probeVideoUrl returns Valid for 206 Partial Content and bounded 200 OK ignoring Range`() {
        withHttpServer({ exchange ->
            when (exchange.requestURI.path) {
                "/partial.mp4" -> {
                    exchange.responseHeaders.set("Content-Type", "video/mp4")
                    exchange.responseHeaders.set("Content-Range", "bytes 0-1023/4096")
                    val bytes = ByteArray(1024) { 0x2A }
                    exchange.sendResponseHeaders(206, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }

                "/large-ignore-range.mp4" -> {
                    exchange.responseHeaders.set("Content-Type", "video/mp4")
                    val totalSize = 2 * 1024 * 1024
                    val chunk = ByteArray(8192) { 0x1B }
                    exchange.sendResponseHeaders(200, totalSize.toLong())
                    var sent = 0
                    while (sent < totalSize) {
                        val toWrite = minOf(chunk.size, totalSize - sent)
                        exchange.responseBody.write(chunk, 0, toWrite)
                        exchange.responseBody.flush()
                        sent += toWrite
                    }
                    exchange.responseBody.close()
                }
            }
        }) { baseUrl ->
            ReelService().use { service ->
                assertEquals(VideoUrlCheckResult.Valid, service.probeVideoUrl("$baseUrl/partial.mp4"))
                assertEquals(VideoUrlCheckResult.Valid, service.probeVideoUrl("$baseUrl/large-ignore-range.mp4"))
            }
        }
    }

    @Test
    fun `probeVideoUrl returns UrlSignatureExpired for 403 and 200 or 206 responses with marker`() {
        withHttpServer({ exchange ->
            val body = "URL signature expired".toByteArray(Charsets.UTF_8)
            when (exchange.requestURI.path) {
                "/expired-403" -> sendFixedBytes(exchange, 403, "text/plain; charset=utf-8", body)
                "/expired-200" -> sendFixedBytes(exchange, 200, "video/mp4", body)
                "/expired-206" -> sendFixedBytes(exchange, 206, "video/mp4", body)
            }
        }) { baseUrl ->
            ReelService().use { service ->
                assertEquals(VideoUrlCheckResult.UrlSignatureExpired, service.probeVideoUrl("$baseUrl/expired-403"))
                assertEquals(VideoUrlCheckResult.UrlSignatureExpired, service.probeVideoUrl("$baseUrl/expired-200"))
                assertEquals(VideoUrlCheckResult.UrlSignatureExpired, service.probeVideoUrl("$baseUrl/expired-206"))
            }
        }
    }

    @Test
    fun `probeVideoUrl returns UnreachableOrInvalid for 404, 416, empty body, html, and blank URL`() {
        withHttpServer({ exchange ->
            when (exchange.requestURI.path) {
                "/missing" -> sendFixedBytes(exchange, 404, "text/plain", "Not Found".toByteArray())
                "/bad-range" -> sendFixedBytes(exchange, 416, "text/plain", "Range Not Satisfiable".toByteArray())
                "/empty" -> sendFixedBytes(exchange, 200, "video/mp4", ByteArray(0))
                "/html" -> sendFixedBytes(exchange, 200, "text/html; charset=utf-8", "<html>error</html>".toByteArray())
            }
        }) { baseUrl ->
            ReelService().use { service ->
                val missing = assertIs<VideoUrlCheckResult.UnreachableOrInvalid>(
                    service.probeVideoUrl("$baseUrl/missing")
                )
                assertTrue(missing.permanent)

                val badRange = assertIs<VideoUrlCheckResult.UnreachableOrInvalid>(
                    service.probeVideoUrl("$baseUrl/bad-range")
                )
                assertTrue(badRange.permanent)

                val empty = assertIs<VideoUrlCheckResult.UnreachableOrInvalid>(
                    service.probeVideoUrl("$baseUrl/empty")
                )
                assertTrue(empty.permanent)

                val html = assertIs<VideoUrlCheckResult.UnreachableOrInvalid>(
                    service.probeVideoUrl("$baseUrl/html")
                )
                assertTrue(html.permanent)

                val blank = assertIs<VideoUrlCheckResult.UnreachableOrInvalid>(
                    service.probeVideoUrl("   ")
                )
                assertTrue(blank.permanent)
            }
        }
    }

    @Test
    fun `downloadFromMedia returns UrlSignatureExpired across status and content types`() {
        withHttpServer({ exchange ->
            val body = "URL signature expired".toByteArray(Charsets.UTF_8)
            when (exchange.requestURI.path) {
                "/dl-403" -> sendFixedBytes(exchange, 403, "text/plain", body)
                "/dl-200-text" -> sendFixedBytes(exchange, 200, "text/plain", body)
                "/dl-200-mp4-expired" -> sendFixedBytes(exchange, 200, "video/mp4", body)
            }
        }) { baseUrl ->
            var uploaded = false
            ReelService(
                videoUploader = { _, _, _, _ ->
                    uploaded = true
                    "https://s3.example/bucket/video.mp4"
                }
            ).use { service ->
                listOf("/dl-403", "/dl-200-text", "/dl-200-mp4-expired").forEach { path ->
                    val media = mediaWithVideo(videoUrl = "$baseUrl$path")
                    assertEquals(
                        DownloadResult.UrlSignatureExpired,
                        service.downloadFromMedia(media = media, mediaId = media.pk, fallbackReelId = "DgswntrqgO4")
                    )
                }
                assertFalse(uploaded)
            }
        }
    }

    @Test
    fun `downloadFromMedia uploads fixed-length and chunked mp4 and rejects empty response`() {
        val sampleVideoBytes = ByteArray(2048) { (it % 127).toByte() }
        withHttpServer({ exchange ->
            when (exchange.requestURI.path) {
                "/ok.mp4" -> sendFixedBytes(exchange, 200, "video/mp4", sampleVideoBytes)
                "/chunked.mp4" -> {
                    exchange.responseHeaders.set("Content-Type", "video/mp4")
                    exchange.sendResponseHeaders(200, 0L)
                    exchange.responseBody.use { it.write(sampleVideoBytes) }
                }
                "/empty.mp4" -> sendFixedBytes(exchange, 200, "video/mp4", ByteArray(0))
            }
        }) { baseUrl ->
            val uploadedLengths = mutableListOf<Long?>()
            val uploadedKeys = mutableListOf<String>()
            val uploadedPayloads = mutableListOf<ByteArray>()
            ReelService(
                videoUploader = { channel, contentLength, key, contentType ->
                    assertEquals("video/mp4", contentType)
                    uploadedLengths.add(contentLength)
                    uploadedKeys.add(key)
                    uploadedPayloads.add(channel.toByteArray())
                    "https://s3.example/myreels/$key"
                }
            ).use { service ->
                val fixedMedia = mediaWithVideo(videoUrl = "$baseUrl/ok.mp4")
                val fixedResult = service.downloadFromMedia(
                    media = fixedMedia,
                    mediaId = fixedMedia.pk,
                    fallbackReelId = "DgswntrqgO4"
                )
                assertEquals(
                    DownloadResult.Success("https://s3.example/myreels/video/3925264356464709008.mp4"),
                    fixedResult
                )

                val chunkedMedia = mediaWithVideo(videoUrl = "$baseUrl/chunked.mp4")
                val chunkedResult = service.downloadFromMedia(
                    media = chunkedMedia,
                    mediaId = chunkedMedia.pk,
                    fallbackReelId = "DgswntrqgO4"
                )
                assertEquals(
                    DownloadResult.Success("https://s3.example/myreels/video/3925264356464709008.mp4"),
                    chunkedResult
                )

                val emptyMedia = mediaWithVideo(videoUrl = "$baseUrl/empty.mp4")
                val emptyResult = service.downloadFromMedia(
                    media = emptyMedia,
                    mediaId = emptyMedia.pk,
                    fallbackReelId = "DgswntrqgO4"
                )
                assertIs<DownloadResult.Failed>(emptyResult)

                assertEquals(listOf(sampleVideoBytes.size.toLong(), null), uploadedLengths)
                assertEquals(2, uploadedPayloads.size)
                assertTrue(uploadedPayloads[0].contentEquals(sampleVideoBytes))
                assertTrue(uploadedPayloads[1].contentEquals(sampleVideoBytes))
                assertEquals(
                    listOf("video/3925264356464709008.mp4", "video/3925264356464709008.mp4"),
                    uploadedKeys
                )
            }
        }
    }

    @Test
    fun `resolver returns valid cached video_url without metadata refresh or download`() = runBlocking {
        val initialMedia = mediaWithVideo(videoUrl = "https://cdn.example/old.mp4")
        val resolved = ResolvedReel(
            mediaId = "3925264356464709008",
            shortcode = "DgswntrqgO4",
            videoUrl = "https://s3.example/myreels/video/3925264356464709008.mp4",
            metadata = initialMedia
        )

        var fetchCalls = 0
        var updateCalls = 0
        var downloadCalls = 0
        var setUrlCalls = 0

        val resolver = ReelPostVideoResolver(
            probeVideoUrl = { VideoUrlCheckResult.Valid },
            downloadFromMedia = { _, _, _ ->
                downloadCalls++
                DownloadResult.Success("should-not-happen")
            },
            fetchInfo = {
                fetchCalls++
                initialMedia
            },
            updateMetadata = { _, _, _, _ ->
                updateCalls++
                resolved
            },
            setVideoUrlByMediaId = { _, _ -> setUrlCalls++ }
        )

        val result = resolver.resolveVideoUrl("DgswntrqgO4", resolved)
        assertEquals("https://s3.example/myreels/video/3925264356464709008.mp4", result)
        assertEquals(0, fetchCalls)
        assertEquals(0, updateCalls)
        assertEquals(0, downloadCalls)
        assertEquals(0, setUrlCalls)
    }

    @Test
    fun `resolver refreshes full metadata and re-downloads when cached video_url returns URL signature expired`() = runBlocking {
        val staleMedia = mediaWithVideo(videoUrl = "https://cdn.example/expired.mp4")
        val freshMedia = mediaWithVideo(videoUrl = "https://cdn.example/fresh.mp4")
        val resolved = ResolvedReel(
            mediaId = "3925264356464709008",
            shortcode = "DgswntrqgO4",
            videoUrl = "https://cdn.example/expired-cached.mp4",
            metadata = staleMedia
        )

        val events = mutableListOf<String>()
        val savedUrls = mutableListOf<Pair<String, String?>>()

        val resolver = ReelPostVideoResolver(
            probeVideoUrl = {
                events.add("probe")
                VideoUrlCheckResult.UrlSignatureExpired
            },
            downloadFromMedia = { media, mediaId, _ ->
                events.add("download:${media.videoVersions?.firstOrNull()?.url}")
                DownloadResult.Success("https://s3.example/myreels/video/$mediaId.mp4")
            },
            fetchInfo = { id ->
                events.add("fetchInfo:$id")
                freshMedia
            },
            updateMetadata = { currentId, newId, shortcode, metadata ->
                events.add("updateMetadata:$currentId->$newId")
                ResolvedReel(
                    mediaId = newId,
                    shortcode = shortcode,
                    videoUrl = resolved.videoUrl,
                    metadata = metadata
                )
            },
            setVideoUrlByMediaId = { mediaId, videoUrl ->
                events.add("setVideoUrl:$mediaId=$videoUrl")
                savedUrls.add(mediaId to videoUrl)
            }
        )

        val result = resolver.resolveVideoUrl("DgswntrqgO4", resolved)
        assertEquals("https://s3.example/myreels/video/3925264356464709008.mp4", result)
        assertEquals(
            listOf(
                "probe",
                "fetchInfo:DgswntrqgO4",
                "updateMetadata:3925264356464709008->3925264356464709008",
                "download:https://cdn.example/fresh.mp4",
                "setVideoUrl:3925264356464709008=https://s3.example/myreels/video/3925264356464709008.mp4"
            ),
            events
        )
        assertEquals(
            listOf<Pair<String, String?>>("3925264356464709008" to "https://s3.example/myreels/video/3925264356464709008.mp4"),
            savedUrls
        )
    }

    @Test
    fun `resolver refreshes full metadata and retries when video_url is null and download hits URL signature expired`() = runBlocking {
        val staleMedia = mediaWithVideo(videoUrl = "https://cdn.example/expired.mp4")
        val freshMedia = mediaWithVideo(videoUrl = "https://cdn.example/fresh.mp4")
        val resolved = ResolvedReel(
            mediaId = "3925264356464709008",
            shortcode = "DgswntrqgO4",
            videoUrl = null,
            metadata = staleMedia
        )

        var fetchCalls = 0
        var updateCalls = 0
        var downloadCalls = 0
        val savedUrls = mutableListOf<Pair<String, String?>>()

        val resolver = ReelPostVideoResolver(
            probeVideoUrl = { error("Should not probe when cached videoUrl is null") },
            downloadFromMedia = { media, mediaId, _ ->
                downloadCalls++
                if (downloadCalls == 1) {
                    assertEquals("https://cdn.example/expired.mp4", media.videoVersions?.firstOrNull()?.url)
                    DownloadResult.UrlSignatureExpired
                } else {
                    assertEquals("https://cdn.example/fresh.mp4", media.videoVersions?.firstOrNull()?.url)
                    DownloadResult.Success("https://s3.example/myreels/video/$mediaId.mp4")
                }
            },
            fetchInfo = {
                fetchCalls++
                freshMedia
            },
            updateMetadata = { _, newId, shortcode, metadata ->
                updateCalls++
                ResolvedReel(newId, shortcode, null, metadata)
            },
            setVideoUrlByMediaId = { mediaId, videoUrl -> savedUrls.add(mediaId to videoUrl) }
        )

        val result = resolver.resolveVideoUrl("DgswntrqgO4", resolved)
        assertEquals("https://s3.example/myreels/video/3925264356464709008.mp4", result)
        assertEquals(1, fetchCalls)
        assertEquals(1, updateCalls)
        assertEquals(2, downloadCalls)
        assertEquals(
            listOf<Pair<String, String?>>("3925264356464709008" to "https://s3.example/myreels/video/3925264356464709008.mp4"),
            savedUrls
        )
    }

    @Test
    fun `resolver re-downloads without fetchInfo when cached video_url is unreachable and cached metadata works`() = runBlocking {
        val cachedMedia = mediaWithVideo(videoUrl = "https://cdn.example/working.mp4")
        val resolved = ResolvedReel(
            mediaId = "3925264356464709008",
            shortcode = "DgswntrqgO4",
            videoUrl = "https://s3.example/myreels/missing.mp4",
            metadata = cachedMedia
        )

        var fetchCalls = 0
        var updateCalls = 0
        var downloadCalls = 0
        val savedUrls = mutableListOf<Pair<String, String?>>()

        val resolver = ReelPostVideoResolver(
            probeVideoUrl = { VideoUrlCheckResult.UnreachableOrInvalid("HTTP 404", permanent = true) },
            downloadFromMedia = { _, mediaId, _ ->
                downloadCalls++
                DownloadResult.Success("https://s3.example/myreels/video/$mediaId.mp4")
            },
            fetchInfo = {
                fetchCalls++
                cachedMedia
            },
            updateMetadata = { _, newId, shortcode, metadata ->
                updateCalls++
                ResolvedReel(newId, shortcode, null, metadata)
            },
            setVideoUrlByMediaId = { mediaId, videoUrl -> savedUrls.add(mediaId to videoUrl) }
        )

        val result = resolver.resolveVideoUrl("DgswntrqgO4", resolved)
        assertEquals("https://s3.example/myreels/video/3925264356464709008.mp4", result)
        assertEquals(0, fetchCalls)
        assertEquals(0, updateCalls)
        assertEquals(1, downloadCalls)
        assertEquals(
            listOf<Pair<String, String?>>("3925264356464709008" to "https://s3.example/myreels/video/3925264356464709008.mp4"),
            savedUrls
        )
    }

    @Test
    fun `resolver falls back to metadata refresh when unreachable cached video_url and stale metadata expire`() = runBlocking {
        val staleMedia = mediaWithVideo(videoUrl = "https://cdn.example/expired.mp4")
        val freshMedia = mediaWithVideo(videoUrl = "https://cdn.example/fresh.mp4")
        val resolved = ResolvedReel(
            mediaId = "3925264356464709008",
            shortcode = "DgswntrqgO4",
            videoUrl = "https://s3.example/myreels/416.mp4",
            metadata = staleMedia
        )

        var fetchCalls = 0
        var updateCalls = 0
        var downloadCalls = 0
        val savedUrls = mutableListOf<Pair<String, String?>>()

        val resolver = ReelPostVideoResolver(
            probeVideoUrl = { VideoUrlCheckResult.UnreachableOrInvalid("HTTP 416", permanent = true) },
            downloadFromMedia = { media, mediaId, _ ->
                downloadCalls++
                if (downloadCalls == 1) {
                    DownloadResult.UrlSignatureExpired
                } else {
                    assertEquals("https://cdn.example/fresh.mp4", media.videoVersions?.firstOrNull()?.url)
                    DownloadResult.Success("https://s3.example/myreels/video/$mediaId.mp4")
                }
            },
            fetchInfo = {
                fetchCalls++
                freshMedia
            },
            updateMetadata = { _, newId, shortcode, metadata ->
                updateCalls++
                ResolvedReel(newId, shortcode, null, metadata)
            },
            setVideoUrlByMediaId = { mediaId, videoUrl -> savedUrls.add(mediaId to videoUrl) }
        )

        val result = resolver.resolveVideoUrl("DgswntrqgO4", resolved)
        assertEquals("https://s3.example/myreels/video/3925264356464709008.mp4", result)
        assertEquals(1, fetchCalls)
        assertEquals(1, updateCalls)
        assertEquals(2, downloadCalls)
        assertEquals(
            listOf<Pair<String, String?>>("3925264356464709008" to "https://s3.example/myreels/video/3925264356464709008.mp4"),
            savedUrls
        )
    }

    @Test
    fun `resolver stops after single metadata refresh and clears dead video_url if retry also expires`() = runBlocking {
        val staleMedia = mediaWithVideo(videoUrl = "https://cdn.example/expired.mp4")
        val resolved = ResolvedReel(
            mediaId = "3925264356464709008",
            shortcode = "DgswntrqgO4",
            videoUrl = "https://cdn.example/dead-cached.mp4",
            metadata = staleMedia
        )

        var fetchCalls = 0
        var updateCalls = 0
        var downloadCalls = 0
        val savedUrls = mutableListOf<Pair<String, String?>>()

        val resolver = ReelPostVideoResolver(
            probeVideoUrl = { VideoUrlCheckResult.UrlSignatureExpired },
            downloadFromMedia = { _, _, _ ->
                downloadCalls++
                DownloadResult.UrlSignatureExpired
            },
            fetchInfo = {
                fetchCalls++
                staleMedia
            },
            updateMetadata = { _, newId, shortcode, metadata ->
                updateCalls++
                ResolvedReel(newId, shortcode, resolved.videoUrl, metadata)
            },
            setVideoUrlByMediaId = { mediaId, videoUrl -> savedUrls.add(mediaId to videoUrl) }
        )

        val result = resolver.resolveVideoUrl("DgswntrqgO4", resolved)
        assertNull(result)
        assertEquals(1, fetchCalls)
        assertEquals(1, updateCalls)
        assertEquals(1, downloadCalls)
        assertEquals(listOf<Pair<String, String?>>("3925264356464709008" to null), savedUrls)
    }

    @Test
    fun `resolver clears expired video_url and returns null when fetchInfo returns null`() = runBlocking {
        val staleMedia = mediaWithVideo(videoUrl = "https://cdn.example/expired.mp4")
        val resolved = ResolvedReel(
            mediaId = "3925264356464709008",
            shortcode = "DgswntrqgO4",
            videoUrl = "https://cdn.example/dead-cached.mp4",
            metadata = staleMedia
        )

        var downloadCalls = 0
        var updateCalls = 0
        val savedUrls = mutableListOf<Pair<String, String?>>()

        val resolver = ReelPostVideoResolver(
            probeVideoUrl = { VideoUrlCheckResult.UrlSignatureExpired },
            downloadFromMedia = { _, _, _ ->
                downloadCalls++
                DownloadResult.Success("should-not-run")
            },
            fetchInfo = { null },
            updateMetadata = { _, newId, shortcode, metadata ->
                updateCalls++
                ResolvedReel(newId, shortcode, null, metadata)
            },
            setVideoUrlByMediaId = { mediaId, videoUrl -> savedUrls.add(mediaId to videoUrl) }
        )

        val result = resolver.resolveVideoUrl("DgswntrqgO4", resolved)
        assertNull(result)
        assertEquals(0, downloadCalls)
        assertEquals(0, updateCalls)
        assertEquals(listOf<Pair<String, String?>>("3925264356464709008" to null), savedUrls)
    }

    @Test
    fun `resolver migrates fallback shortcode media_id to numeric pk during metadata refresh`() = runBlocking {
        val oldFallbackMedia = mediaWithVideo(
            shortcode = "DgswntrqgO4",
            pk = null,
            videoUrl = "https://cdn.example/expired.mp4"
        )
        val refreshedMedia = mediaWithVideo(
            shortcode = "DgswntrqgO4",
            pk = "3925264356464709008",
            videoUrl = "https://cdn.example/fresh.mp4"
        )
        val resolved = ResolvedReel(
            mediaId = "DgswntrqgO4",
            shortcode = "DgswntrqgO4",
            videoUrl = "https://cdn.example/expired-cached.mp4",
            metadata = oldFallbackMedia
        )

        val updateArgs = mutableListOf<Pair<String, String>>()
        val downloadMediaIds = mutableListOf<String>()
        val savedUrls = mutableListOf<Pair<String, String?>>()

        val resolver = ReelPostVideoResolver(
            probeVideoUrl = { VideoUrlCheckResult.UrlSignatureExpired },
            downloadFromMedia = { _, mediaId, _ ->
                downloadMediaIds.add(mediaId)
                DownloadResult.Success("https://s3.example/myreels/video/$mediaId.mp4")
            },
            fetchInfo = { refreshedMedia },
            updateMetadata = { currentMediaId, newMediaId, shortcode, metadata ->
                updateArgs.add(currentMediaId to newMediaId)
                ResolvedReel(newMediaId, shortcode, resolved.videoUrl, metadata)
            },
            setVideoUrlByMediaId = { mediaId, videoUrl -> savedUrls.add(mediaId to videoUrl) }
        )

        val result = resolver.resolveVideoUrl("DgswntrqgO4", resolved)
        assertEquals("https://s3.example/myreels/video/3925264356464709008.mp4", result)
        assertEquals(listOf("DgswntrqgO4" to "3925264356464709008"), updateArgs)
        assertEquals(listOf("3925264356464709008"), downloadMediaIds)
        assertEquals(
            listOf<Pair<String, String?>>("3925264356464709008" to "https://s3.example/myreels/video/3925264356464709008.mp4"),
            savedUrls
        )
    }
}
