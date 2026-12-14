package moe.bitt

import io.bitnik212.instagram.reels.api.ShortcodeMedia
import io.ktor.server.application.*
import io.ktor.server.config.ApplicationConfig
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.*
import io.sentry.Sentry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import moe.bitt.reels.api.db.entity.ReelEntity
import moe.bitt.reels.api.repository.ReelRepository
import moe.bitt.reels.api.resolveMediaId
import moe.bitt.reels.api.service.ReelPostVideoResolver
import moe.bitt.reels.api.service.ReelService
import moe.bitt.reels.api.service.ResolvedReel
import net.proxyline.client.ProxyLineClient
import net.proxyline.service.ProxyLineService
import org.koin.ktor.ext.inject
import java.net.Proxy


fun Application.configureRouting() {

    val config by inject<ApplicationConfig>()

    val proxyLineApiKey = config.propertyOrNull("proxyline.api-key")?.getString()?.takeIf { it.isNotBlank() }
    val rotatingProxies = if (proxyLineApiKey != null) {
        val rotatingProxies = mutableMapOf<Proxy, String>()
        val hostname = config.propertyOrNull("proxyline.hostname")?.getString()?.takeIf { it.isNotBlank() }
            ?: "panel.proxyline.net"
        val tag = config.propertyOrNull("proxyline.tag")?.getString()?.takeIf { it.isNotBlank() }
            ?: "myreels"
        val proxyLineService = ProxyLineService(
            ProxyLineClient(
                apiKey = proxyLineApiKey,
                hostname = hostname
            )
        )
        runBlocking {
            try {
                proxyLineService.httpProxiesUrlByTag(tag).forEach {
                    rotatingProxies[it.toHttpProxy()] = it.authority
                }
                rotatingProxies.toMap()
            } catch (e: Exception) {
                log.warn("ProxyLine API error: ${e.message}", e)
                emptyMap()
            }
        }
    } else {
        log.info("ProxyLine API key is not configured; proxy usage is disabled.")
        emptyMap()
    }

    val service = ReelService(
        rotatingProxies = rotatingProxies
    )

    val reelRepository = ReelRepository()

    suspend fun fetchMediaInfo(reelId: String): ShortcodeMedia? = try {
        service.info(reelId = reelId)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        e.printStackTrace()
        if (Sentry.isEnabled()) {
            Sentry.captureException(e)
        }
        null
    }

    val postVideoResolver = ReelPostVideoResolver(
        probeVideoUrl = service::probeVideoUrl,
        downloadFromMedia = service::downloadFromMedia,
        fetchInfo = ::fetchMediaInfo,
        updateMetadata = { currentMediaId, newMediaId, shortcode, metadata ->
            val updated = reelRepository.updateMetadata(
                currentMediaId = currentMediaId,
                newMediaId = newMediaId,
                reelId = shortcode,
                metadata = metadata
            )
            ResolvedReel(
                mediaId = updated.mediaId,
                shortcode = updated.reelId,
                videoUrl = updated.videoUrl,
                metadata = updated.metaData
            )
        },
        setVideoUrlByMediaId = reelRepository::setVideoUrlByMediaId,
        onWarning = { msg -> log.warn(msg) }
    )

    suspend fun saveReelIfNotExist(reelId: String): ResolvedReel? {
        reelRepository.findByMediaIdOrReelId(reelId)?.let { entity ->
            return ResolvedReel(
                mediaId = entity.mediaId,
                shortcode = entity.reelId,
                videoUrl = entity.videoUrl,
                metadata = entity.metaData
            )
        }

        val shortCodeMedia = fetchMediaInfo(reelId) ?: return null
        return try {
            val mediaId = shortCodeMedia.resolveMediaId(fallback = reelId)
            val storedShortcode = shortCodeMedia.shortcode.takeIf { it.isNotBlank() } ?: reelId
            reelRepository.insert(
                mediaId = mediaId,
                reelId = storedShortcode,
                metadata = shortCodeMedia
            )
            val saved = reelRepository.findByMediaId(mediaId)
            ResolvedReel(
                mediaId = saved?.mediaId ?: mediaId,
                shortcode = saved?.reelId ?: storedShortcode,
                videoUrl = saved?.videoUrl,
                metadata = saved?.metaData ?: shortCodeMedia
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            e.printStackTrace()
            if (Sentry.isEnabled()) {
                Sentry.captureException(e)
            }
            null
        }
    }

    routing {
        get("/reels/metadata") {
            val reelIds = call.request.queryParameters["reel_ids"]?.split(",")?.filter { it.isNotBlank() }
                ?: return@get call.respondError("Missing or empty reel_ids query parameter")

            val cachedReels = reelRepository.findByReelIds(reelIds)
            val cachedByMediaId = cachedReels.associateBy { it.mediaId }
            val cachedByShortcode = cachedReels.associateBy { it.reelId }
            fun findCached(id: String): ReelEntity? = cachedByMediaId[id] ?: cachedByShortcode[id]

            val missingIds = reelIds.filter { findCached(it) == null }.distinct()

            val fetchedMap = if (missingIds.isNotEmpty()) {
                coroutineScope {
                    missingIds.map { id ->
                        async {
                            try {
                                saveReelIfNotExist(id)?.metadata?.let { id to it }
                            } catch (e: Exception) {
                                e.printStackTrace()
                                if (Sentry.isEnabled()) {
                                    Sentry.captureException(e)
                                }
                                null
                            }
                        }
                    }.awaitAll()
                }.filterNotNull().toMap()
            } else {
                emptyMap()
            }

            val result = reelIds.mapNotNull { id ->
                findCached(id)?.metaData ?: fetchedMap[id]
            }

            call.respondJson(result)
        }
    
        get("/reels/metadata/search") {
            val text = call.request.queryParameters["text"] ?: ""
            val shortcodes = call.request.queryParameters["shortcodes"]?.split(",")?.filter { it.isNotBlank() }
            
            if (text.isBlank() && shortcodes.isNullOrEmpty()) {
                return@get call.respondError("Provide either 'text' or 'shortcodes' query parameter")
            }

            val result = reelRepository.search(text = text, shortcodes = shortcodes)
            call.respondJson(result.map { it.metaData })
        }

        get("/reels/{reel_id}") {
            val reelId = call.parameters["reel_id"] ?: return@get call.respondError("Invalid reel_id")
            val metadata: ShortcodeMedia = saveReelIfNotExist(reelId)?.metadata ?: let {
                return@get call.respondError("Reel not found")
            }
            call.respondJson(
                data = metadata
            )
        }

        post("/reels/{reel_id}") {
            val isRedirect = call.parameters["redirect"]?.toBoolean() ?: true
            val reelId = call.parameters["reel_id"] ?: return@post call.respondError("Invalid reel_id")
            val resolved = saveReelIfNotExist(reelId) ?: let {
                return@post call.respondError("Reel not found")
            }
            val url = postVideoResolver.resolveVideoUrl(
                requestReelId = reelId,
                resolved = resolved
            ) ?: let { return@post call.respondError("Reel not found") }

            if (isRedirect) {
                call.respondRedirect(url=url)
            } else {
                call.respondJson(
                    data = mapOf("url" to url)
                )
            }

        }
    }
}
