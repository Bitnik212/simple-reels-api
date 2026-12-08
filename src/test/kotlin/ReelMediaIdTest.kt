package moe.bitt

import io.bitnik212.instagram.reels.api.ShortcodeMedia
import moe.bitt.reels.api.db.table.ReelsTable
import moe.bitt.reels.api.reelVideoS3Key
import moe.bitt.reels.api.resolveMediaId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ReelMediaIdTest {

    @Test
    fun `resolveMediaId prefers pk over id and fallback`() {
        val media = ShortcodeMedia(
            typename = "XDTMediaDict",
            code = "DZ5VyKglM2Q",
            pk = "3925264356464709008",
            id = "3925264356464709008_46745471350"
        )

        assertEquals("3925264356464709008", media.resolveMediaId(fallback = "DZ5VyKglM2Q"))
    }

    @Test
    fun `resolveMediaId falls back to normalized id when pk is missing`() {
        val compoundIdMedia = ShortcodeMedia(
            typename = "XDTMediaDict",
            code = "DZ5VyKglM2Q",
            pk = null,
            id = "3925264356464709008_46745471350"
        )
        assertEquals("3925264356464709008", compoundIdMedia.resolveMediaId(fallback = "DZ5VyKglM2Q"))

        val polarisIdMedia = ShortcodeMedia(
            typename = "XIGPolarisVideoMedia",
            code = "DJzul4FO-eV",
            pk = null,
            id = "POLARIS_3635454237195626389"
        )
        assertEquals("3635454237195626389", polarisIdMedia.resolveMediaId(fallback = "DJzul4FO-eV"))

        val plainIdMedia = ShortcodeMedia(
            typename = "XDTMediaDict",
            code = "DZ5VyKglM2Q",
            pk = "   ",
            id = "3635454237195626389"
        )
        assertEquals("3635454237195626389", plainIdMedia.resolveMediaId(fallback = "DZ5VyKglM2Q"))
    }

    @Test
    fun `resolveMediaId falls back to shortcode when pk and id are absent`() {
        val media = ShortcodeMedia(
            typename = "XIGPolarisVideoMedia",
            code = "DJzul4FO-eV",
            pk = null,
            id = null
        )

        assertEquals("DJzul4FO-eV", media.resolveMediaId(fallback = "DJzul4FO-eV"))
    }

    @Test
    fun `reelVideoS3Key uses mediaId`() {
        assertEquals("video/3635454237195626389.mp4", reelVideoS3Key("3635454237195626389"))
    }

    @Test
    fun `ReelsTable enforces uniqueness on media_id instead of reel_id`() {
        val mediaIdIndex = ReelsTable.indices.firstOrNull { it.columns == listOf(ReelsTable.media_id) }
        val reelIdIndex = ReelsTable.indices.firstOrNull { it.columns == listOf(ReelsTable.reel_id) }

        assertNotNull(mediaIdIndex)
        assertTrue(mediaIdIndex.unique)

        assertNotNull(reelIdIndex)
        assertFalse(reelIdIndex.unique)
    }
}
