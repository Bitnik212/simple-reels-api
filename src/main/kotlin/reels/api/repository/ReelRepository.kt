package moe.bitt.reels.api.repository

import io.bitnik212.instagram.reels.api.ShortcodeMedia
import kotlinx.datetime.toKotlinLocalDateTime
import moe.bitt.reels.api.db.entity.ReelEntity
import moe.bitt.reels.api.db.table.ReelsTable
import org.jetbrains.exposed.sql.*
import java.time.LocalDateTime


class ReelRepository: CommonRepository<ReelEntity>(ReelEntity) {

    suspend fun insert(mediaId: String, reelId: String, metadata: ShortcodeMedia) = suspendTransaction {
        ReelsTable.insertIgnore {
            it[ReelsTable.media_id] = mediaId
            it[ReelsTable.reel_id] = reelId
            it[ReelsTable.metadata] = metadata
            it[ReelsTable.created_at] = LocalDateTime.now().toKotlinLocalDateTime()
        }
    }

    suspend fun setVideoUrlByMediaId(mediaId: String, videoUrl: String?) = suspendTransaction {
        ReelEntity.find { ReelsTable.media_id eq mediaId }.firstOrNull()?.apply {
            this.videoUrl = videoUrl
        }
    }

    suspend fun updateMetadata(
        currentMediaId: String,
        newMediaId: String,
        reelId: String,
        metadata: ShortcodeMedia
    ): ReelEntity = suspendTransaction {
        val existingByNew = ReelEntity.find { ReelsTable.media_id eq newMediaId }.firstOrNull()
        val existingByCurrent = if (currentMediaId == newMediaId) {
            existingByNew
        } else {
            ReelEntity.find { ReelsTable.media_id eq currentMediaId }.firstOrNull()
        }

        when {
            existingByNew != null -> {
                existingByNew.reelId = reelId
                existingByNew.metaData = metadata
                if (existingByCurrent != null && existingByCurrent.id != existingByNew.id) {
                    if (existingByNew.videoUrl.isNullOrBlank() && !existingByCurrent.videoUrl.isNullOrBlank()) {
                        existingByNew.videoUrl = existingByCurrent.videoUrl
                    }
                    existingByCurrent.delete()
                }
                existingByNew
            }

            existingByCurrent != null -> {
                existingByCurrent.mediaId = newMediaId
                existingByCurrent.reelId = reelId
                existingByCurrent.metaData = metadata
                existingByCurrent
            }

            else -> {
                ReelsTable.insertIgnore {
                    it[ReelsTable.media_id] = newMediaId
                    it[ReelsTable.reel_id] = reelId
                    it[ReelsTable.metadata] = metadata
                    it[ReelsTable.created_at] = LocalDateTime.now().toKotlinLocalDateTime()
                }
                ReelEntity.find { ReelsTable.media_id eq newMediaId }.first()
            }
        }
    }

    suspend fun setVideoUrl(reelId: String, videoUrl: String) = suspendTransaction {
        ReelEntity.find {
            (ReelsTable.media_id eq reelId) or (ReelsTable.reel_id eq reelId)
        }.firstOrNull()?.apply {
            this.videoUrl = videoUrl
        }
    }

    suspend fun findByMediaId(mediaId: String) = suspendTransaction {
        ReelEntity.find { ReelsTable.media_id eq mediaId }.firstOrNull()
    }

    suspend fun findByReelId(reelId: String) = suspendTransaction {
        ReelEntity.find { ReelsTable.reel_id eq reelId }.firstOrNull()
    }

    suspend fun findByMediaIdOrReelId(identifier: String) = suspendTransaction {
        ReelEntity.find { ReelsTable.media_id eq identifier }.firstOrNull()
            ?: ReelEntity.find { ReelsTable.reel_id eq identifier }.firstOrNull()
    }

    suspend fun findByReelIds(reelIds: List<String>) = suspendTransaction {
        ReelEntity.find {
            (ReelsTable.media_id inList reelIds) or (ReelsTable.reel_id inList reelIds)
        }.toList()
    }

    suspend fun search(text: String, shortcodes: List<String>? = null) = suspendTransaction {
        val query = ReelsTable.selectAll()

        if (!shortcodes.isNullOrEmpty()) {
            query.andWhere {
                (ReelsTable.media_id inList shortcodes) or (ReelsTable.reel_id inList shortcodes)
            }
        }

        if (text.isNotBlank()) {
            val captionPath = ReelsTable.metadata.jsonbPathText("edge_media_to_caption", "edges", "0", "node", "text")
            query.andWhere { captionPath.lowerCase() like "%${text.lowercase()}%" }
        }

        ReelEntity.wrapRows(query).toList()
    }

}
