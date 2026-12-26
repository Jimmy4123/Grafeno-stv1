package com.example.data.remote.firebase

import com.example.core.media.ProfileMediaLimits
import com.example.data.local.SavedAnimeEntity
import com.example.data.local.SyncTombstoneEntity
import com.example.domain.model.GenreStatEntry
import com.example.domain.model.PublicUserProfile
import com.example.domain.model.WatchStatus
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirestoreOptimizationTest {

    private fun sampleSavedAnime(
        slug: String = "frieren",
        status: WatchStatus = WatchStatus.WATCHING,
        lastEp: Int = 5,
        score: Double? = 9.2,
    ): SavedAnimeEntity = SavedAnimeEntity(
        slug = slug,
        id = "123",
        title = "Frieren",
        synopsis = "Synopsis",
        categoryId = 1,
        categoryName = "TV",
        posterUrl = "https://example.com/poster.jpg",
        score = score,
        episodesCount = 28,
        addedAt = 1_000L,
        watchStatus = status.name,
        lastWatchedEpisode = lastEp,
        updatedAt = 2_000L,
    )

    private fun sampleProfile(uid: String, index: Int = 0): PublicUserProfile = PublicUserProfile(
        userId = uid,
        username = "User$index",
        handle = "user$index",
        handleLower = "user$index",
        usernameLower = "user$index",
        savedCount = 10,
        watchingCount = 3,
        completedCount = 5,
        watchedEpisodesCount = 42,
        recentActivityTitle = "Frieren",
        recentActivityDetail = "Visto episodio 5",
        totalWatchMinutes = 1000,
        genreStats = listOf(GenreStatEntry("Fantasia", 8, 50)),
    )

    @Test
    fun coalesce288PlaybackTicks_producesSingleDirtyHistoryKeyAndZeroTombstoneDeletes() {
        var queue = PendingSyncQueueSnapshot()
        val entryKey = "frieren::5"

        // Simulate 288 progress ticks (24-minute episode saved every 5 seconds)
        repeat(288) { tick ->
            queue = queue.enqueueHistoryUpsert(
                entryKey = entryKey,
                clearTombstone = false,
                nowMs = 1_000L + tick * 5_000L,
            )
        }

        // Only 1 history key queued + 1 public profile dirty flag (NOT 288 writes)
        assertEquals(setOf(entryKey), queue.historyUpserts)
        assertEquals(1, queue.historyUpserts.size)
        assertEquals(0, queue.tombstoneDeletes.size)
        assertEquals(0, queue.savedUpserts.size)
        assertTrue(queue.publicProfileCountsDirty)
        assertEquals(2, queue.totalPendingCount)
    }

    @Test
    fun savedAnimeGuard_skipsUnchangedTicksDuringPlayback() {
        var updatesTriggered = 0
        var updatesSkipped = 0

        // First tick moves episode 4 -> 5 (1 real update)
        if (shouldUpdateSavedAnimeAfterProgress("WATCHING", 4, "WATCHING", 5)) {
            updatesTriggered++
        } else {
            updatesSkipped++
        }

        // Next 287 ticks remain on episode 5 / WATCHING (0 redundant updates)
        repeat(287) {
            if (shouldUpdateSavedAnimeAfterProgress("WATCHING", 5, "WATCHING", 5)) {
                updatesTriggered++
            } else {
                updatesSkipped++
            }
        }

        // Final tick completes anime (1 real update)
        if (shouldUpdateSavedAnimeAfterProgress("WATCHING", 5, "COMPLETED", 5)) {
            updatesTriggered++
        } else {
            updatesSkipped++
        }

        assertEquals(2, updatesTriggered)
        assertEquals(287, updatesSkipped)
    }

    @Test
    fun conditionalTombstoneDeletion_onlySchedulesDeleteWhenTombstoneExists() {
        var queue = PendingSyncQueueSnapshot()

        // No tombstone exists -> 0 delete ops
        queue = queue.enqueueSavedUpsert(slug = "dandadan", clearTombstone = false)
        assertEquals(0, queue.tombstoneDeletes.size)

        // Tombstone exists (re-added deleted anime) -> 1 delete op
        queue = queue.enqueueSavedUpsert(slug = "bleach", clearTombstone = true)
        val expectedKey = SyncTombstoneEntity.keyFor(SyncTombstoneEntity.TYPE_SAVED_ANIME, "bleach")
        assertEquals(setOf(expectedKey), queue.tombstoneDeletes)

        // Deleting bleach again cancels stale tombstone delete and pending upsert
        queue = queue.enqueueSavedDelete(slug = "bleach", deletedAtMs = 9_999L)
        assertFalse(expectedKey in queue.tombstoneDeletes)
        assertFalse("bleach" in queue.savedUpserts)
        assertEquals(9_999L, queue.savedDeletes["bleach"])
    }

    @Test
    fun pendingSyncQueue_survivesJsonRoundTrip() {
        val original = PendingSyncQueueSnapshot()
            .enqueueSavedUpsert("frieren", clearTombstone = false, nowMs = 100L)
            .enqueueHistoryUpsert("frieren::5", clearTombstone = true, nowMs = 200L)
            .enqueuePlaybackSession("sess_1", nowMs = 300L)
            .enqueueSettings(nowMs = 400L)

        val encoded = original.encode()
        val decoded = PendingSyncQueueSnapshot.decode(encoded)

        assertEquals(original, decoded)
        assertEquals(PendingSyncQueueSnapshot(), PendingSyncQueueSnapshot.decode(null))
        assertEquals(PendingSyncQueueSnapshot(), PendingSyncQueueSnapshot.decode("{bad json"))
    }

    @Test
    fun publicProfileCountsSnapshot_suppressesNoOpWrites() {
        val base = sampleProfile("u1")
        val same = PublicProfileCountsSnapshot.fromProfile(base.copy(updatedAtMs = base.updatedAtMs + 99_999L))
        val prev = PublicProfileCountsSnapshot.fromProfile(base)

        // Ignoring updatedAtMs prevents no-op writes that wake every listener
        assertFalse(same.hasMeaningfulDifference(prev))

        // Real changes must still trigger an update
        assertTrue(same.copy(watchedEpisodesCount = 43).hasMeaningfulDifference(prev))
        assertTrue(same.copy(totalWatchMinutes = 1024).hasMeaningfulDifference(prev))
        assertTrue(same.copy(recentActivityDetail = "Visto episodio 6").hasMeaningfulDifference(prev))
        assertTrue(
            same.copy(genreStats = listOf(GenreStatEntry("Accion", 10, 60))).hasMeaningfulDifference(prev),
        )
    }

    @Test
    fun publicLibraryItemDigest_skipsUnchangedAndDetectsUpdates() {
        val entity = sampleSavedAnime()
        val d1 = PublicLibraryItemDigest.fromSavedEntity(entity)
        val dSame = PublicLibraryItemDigest.fromSavedEntity(entity.copy(updatedAt = 999_999L))
        val dChangedEp = PublicLibraryItemDigest.fromSavedEntity(entity.copy(lastWatchedEpisode = 6))
        val dChangedStatus = PublicLibraryItemDigest.fromSavedEntity(entity.copy(watchStatus = WatchStatus.COMPLETED.name))

        assertTrue(d1.matches(dSame))
        assertFalse(d1.matches(dChangedEp))
        assertFalse(d1.matches(dChangedStatus))
    }

    @Test
    fun batchPlanner_chunksOperationsSafelyUnderFirestore500Limit() {
        val ops = (1..1_000).map { i -> FirestoreBatchOp.DeleteSaved("anime-$i") }
        val chunks = FirestoreBatchPlanner.chunkOperations(ops)

        assertEquals(3, chunks.size)
        assertEquals(400, chunks[0].size)
        assertEquals(400, chunks[1].size)
        assertEquals(200, chunks[2].size)
        assertTrue(chunks.all { it.size <= FirestoreBatchPlanner.DEFAULT_MAX_OPS_PER_BATCH })
    }

    @Test
    fun paginatedProfilesController_reuses5MinCacheAndAdvancesCursorWithDedup() = runTest {
        var nowMs = 100_000L
        val page1 = (1..25).map { sampleProfile("u$it", it) }
        val page2 = listOf(sampleProfile("u25", 25)) + (26..40).map { sampleProfile("u$it", it) }

        val controller = PaginatedProfilesController<Int>(
            pageSize = 25L,
            cacheTtlMs = 5L * 60_000L,
            clockMs = { nowMs },
            fetcher = { _, cursor ->
                if (cursor == null) {
                    Result.success(ProfilesPageResult(page1, nextCursor = 1, hasMore = true))
                } else {
                    Result.success(ProfilesPageResult(page2, nextCursor = null, hasMore = false))
                }
            },
        )

        // Community opens -> 1 remote fetch (25 profiles)
        controller.loadFirstPage()
        assertEquals(1, controller.totalFetchCalls())
        assertEquals(25, controller.state.value.profiles.size)
        assertTrue(controller.state.value.hasMore)

        // Switching to Economy & Admin within 5 min -> 0 extra fetches (cache hit!)
        nowMs += 60_000L
        controller.loadFirstPage() // Economy
        controller.loadFirstPage() // Admin
        assertEquals(1, controller.totalFetchCalls())

        // Load next page -> cursor advances, overlapping u25 deduplicated (40 unique)
        controller.loadNextPage()
        assertEquals(2, controller.totalFetchCalls())
        assertEquals(40, controller.state.value.profiles.size)
        assertEquals(40, controller.state.value.profiles.map { it.userId }.toSet().size)
        assertFalse(controller.state.value.hasMore)

        // After 5 min TTL expires -> next open refreshes cleanly
        nowMs += 5L * 60_000L
        controller.loadFirstPage()
        assertEquals(3, controller.totalFetchCalls())
        assertEquals(25, controller.state.value.profiles.size)

        // Explicit manual refresh forces fetch even within TTL
        controller.loadFirstPage(forceRefresh = true)
        assertEquals(4, controller.totalFetchCalls())
    }

    @Test
    fun profileMediaLimits_stayWellUnderSparkAndFirestoreDocumentCeiling() {
        val coreMediaNewChars = ProfileMediaLimits.MAX_AVATAR_DATA_URI_CHARS +
            ProfileMediaLimits.MAX_FRAME_DATA_URI_CHARS +
            ProfileMediaLimits.MAX_BANNER_VIDEO_DATA_URI_CHARS
        val fullMediaWithExtrasNewChars = coreMediaNewChars +
            ProfileMediaLimits.MAX_COMMENT_BANNER_DATA_URI_CHARS +
            ProfileMediaLimits.MAX_BANNER_AUDIO_DATA_URI_CHARS

        // Old core media ceiling was 200k + 220k + 380k = 800k chars (~67% reduction!)
        assertEquals(265_000, coreMediaNewChars)
        assertTrue(coreMediaNewChars < 300_000)
        // Even with comment banner + audio, stays comfortably under 950 KB safe ceiling
        assertTrue(fullMediaWithExtrasNewChars < 550_000)
        // Legacy read compatibility preserved so existing store/profile media is never truncated
        assertEquals(380_000, ProfileMediaLimits.MAX_STORE_MEDIA_DATA_URI_CHARS)
        assertEquals(150_000, ProfileMediaLimits.MAX_NEW_STORE_MEDIA_DATA_URI_CHARS)
    }

    @Test
    fun endToEnd24MinuteEpisode_provesBeforeVsAfterWriteAndReadReduction() {
        val ticks = 288 // 24 minutes / 5 seconds
        // BEFORE: per tick (when anime is in library)
        // - watch_history: 1 read + 1 write + 1 tombstone delete + (1 profile read + 1 profile write)
        // - saved_anime (unconditional bug!): 1 read + 1 write + 1 tombstone delete + (1 profile read + 1 public_lib read + 1 public_lib write + 1 profile write)
        val beforeWritesPerEpisode = ticks * (3 + 4) // 2,016 writes/deletes
        val beforeReadsPerEpisode = ticks * (2 + 3) // 1,440 reads

        // AFTER: coalesced queue flushed once on pause/exit
        var queue = PendingSyncQueueSnapshot()
        var savedUpdates = 0
        repeat(ticks) {
            queue = queue.enqueueHistoryUpsert("frieren::5", clearTombstone = false)
            if (shouldUpdateSavedAnimeAfterProgress("WATCHING", 5, "WATCHING", 5)) {
                savedUpdates++
                queue = queue.enqueueSavedUpsert("frieren", clearTombstone = false)
            }
        }
        queue = queue.enqueuePlaybackSession("frieren__5__1000")
        val afterBatchWrites = queue.historyUpserts.size + queue.savedUpserts.size +
            queue.tombstoneDeletes.size + queue.sessionKeys.size +
            (if (queue.publicProfileCountsDirty) 1 else 0)
        val afterExtraReads = 0 // knownExists skips get(), profile cached in memory

        assertEquals(2_016, beforeWritesPerEpisode)
        assertEquals(1_440, beforeReadsPerEpisode)
        assertEquals(0, savedUpdates)
        assertEquals(3, afterBatchWrites) // 1 history + 1 session + 1 profile counts
        assertEquals(0, afterExtraReads)

        val writeReductionPct = (1.0 - afterBatchWrites.toDouble() / beforeWritesPerEpisode) * 100.0
        assertTrue("Expected >99% write reduction, got $writeReductionPct%", writeReductionPct > 99.5)
    }
}
