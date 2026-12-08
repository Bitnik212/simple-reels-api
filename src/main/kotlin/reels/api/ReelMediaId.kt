package moe.bitt.reels.api

import io.bitnik212.instagram.reels.api.ShortcodeMedia

fun ShortcodeMedia.resolveMediaId(fallback: String): String = mediaId ?: fallback

fun reelVideoS3Key(mediaId: String): String = "video/$mediaId.mp4"
