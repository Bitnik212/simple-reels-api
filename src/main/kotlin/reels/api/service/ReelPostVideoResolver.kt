package moe.bitt.reels.api.service

import io.bitnik212.instagram.reels.api.ShortcodeMedia
import moe.bitt.reels.api.resolveMediaId

data class ResolvedReel(
    val mediaId: String,
    val shortcode: String,
    val videoUrl: String?,
    val metadata: ShortcodeMedia
)

/**
 * Resolves a playable video URL for `POST /reels/{reel_id}`, verifying cached URLs
 * and running a full metadata refresh + conditional re-download when a URL signature expires.
 */
class ReelPostVideoResolver(
    private val probeVideoUrl: suspend (String) -> VideoUrlCheckResult,
    private val downloadFromMedia: suspend (media: ShortcodeMedia, mediaId: String, fallbackReelId: String) -> DownloadResult,
    private val fetchInfo: suspend (String) -> ShortcodeMedia?,
    private val updateMetadata: suspend (
        currentMediaId: String,
        newMediaId: String,
        reelId: String,
        metadata: ShortcodeMedia
    ) -> ResolvedReel,
    private val setVideoUrlByMediaId: suspend (mediaId: String, videoUrl: String?) -> Unit,
    private val onWarning: (String) -> Unit = {}
) {

    suspend fun resolveVideoUrl(requestReelId: String, resolved: ResolvedReel): String? {
        var clearVideoUrlOnFailure = false
        val cachedVideoUrl = resolved.videoUrl

        if (!cachedVideoUrl.isNullOrBlank()) {
            when (val check = probeVideoUrl(cachedVideoUrl)) {
                VideoUrlCheckResult.Valid -> return cachedVideoUrl

                VideoUrlCheckResult.UrlSignatureExpired -> {
                    onWarning(
                        "Cached video_url returned URL signature expired for reel=${resolved.shortcode} " +
                            "(mediaId=${resolved.mediaId}); running full metadata update and re-download."
                    )
                    return refreshMetadataAndDownload(
                        current = resolved,
                        requestReelId = requestReelId,
                        clearVideoUrlOnFailure = true
                    )
                }

                is VideoUrlCheckResult.UnreachableOrInvalid -> {
                    onWarning(
                        "Cached video_url is invalid/unreachable (${check.reason}) for reel=${resolved.shortcode} " +
                            "(mediaId=${resolved.mediaId}); re-downloading."
                    )
                    clearVideoUrlOnFailure = check.permanent
                }
            }
        }

        return when (val firstAttempt = downloadFromMedia(resolved.metadata, resolved.mediaId, resolved.shortcode)) {
            is DownloadResult.Success -> {
                setVideoUrlByMediaId(resolved.mediaId, firstAttempt.videoUrl)
                firstAttempt.videoUrl
            }

            is DownloadResult.UrlSignatureExpired -> {
                onWarning(
                    "Download returned URL signature expired for reel=${resolved.shortcode} " +
                        "(mediaId=${resolved.mediaId}); running full metadata update and retrying download."
                )
                refreshMetadataAndDownload(
                    current = resolved,
                    requestReelId = requestReelId,
                    clearVideoUrlOnFailure = clearVideoUrlOnFailure
                )
            }

            is DownloadResult.Failed -> {
                onWarning(
                    "Download failed (${firstAttempt.reason}) for reel=${resolved.shortcode} " +
                        "(mediaId=${resolved.mediaId}); running full metadata update and retrying download."
                )
                refreshMetadataAndDownload(
                    current = resolved,
                    requestReelId = requestReelId,
                    clearVideoUrlOnFailure = clearVideoUrlOnFailure
                )
            }
        }
    }

    private suspend fun refreshMetadataAndDownload(
        current: ResolvedReel,
        requestReelId: String,
        clearVideoUrlOnFailure: Boolean
    ): String? {
        val refreshed = refreshFullMetadata(current = current, requestReelId = requestReelId)
        if (refreshed == null) {
            if (clearVideoUrlOnFailure) {
                setVideoUrlByMediaId(current.mediaId, null)
            }
            return null
        }

        return when (val retryAttempt = downloadFromMedia(refreshed.metadata, refreshed.mediaId, refreshed.shortcode)) {
            is DownloadResult.Success -> {
                setVideoUrlByMediaId(refreshed.mediaId, retryAttempt.videoUrl)
                retryAttempt.videoUrl
            }

            is DownloadResult.UrlSignatureExpired -> {
                onWarning(
                    "Retry download still returned URL signature expired for reel=${refreshed.shortcode} " +
                        "(mediaId=${refreshed.mediaId})."
                )
                if (clearVideoUrlOnFailure) {
                    setVideoUrlByMediaId(refreshed.mediaId, null)
                }
                null
            }

            is DownloadResult.Failed -> {
                onWarning(
                    "Retry download failed (${retryAttempt.reason}) for reel=${refreshed.shortcode} " +
                        "(mediaId=${refreshed.mediaId})."
                )
                if (clearVideoUrlOnFailure) {
                    setVideoUrlByMediaId(refreshed.mediaId, null)
                }
                null
            }
        }
    }

    private suspend fun refreshFullMetadata(current: ResolvedReel, requestReelId: String): ResolvedReel? {
        val lookupId = current.shortcode.takeIf { it.isNotBlank() } ?: requestReelId
        val freshMedia = fetchInfo(lookupId) ?: return null
        val newMediaId = freshMedia.resolveMediaId(fallback = current.mediaId)
        val newShortcode = freshMedia.shortcode.takeIf { it.isNotBlank() } ?: lookupId
        return updateMetadata(current.mediaId, newMediaId, newShortcode, freshMedia)
    }
}
