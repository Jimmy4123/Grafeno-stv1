package com.example.data.remote.firebase

import com.example.data.local.PlaybackSessionEntity
import com.example.data.local.SavedAnimeEntity
import com.example.data.local.SyncTombstoneEntity
import com.example.data.local.WatchHistoryEntity
import com.example.domain.model.GenreStatEntry
import com.example.domain.model.PublicUserProfile
import com.example.domain.model.WatchStatus
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicLong

/**
 * Snapshot of the lightweight, non-media fields updated on `public_profiles/{uid}` during sync.
 * Comparing snapshots (excluding `updatedAtMs`) avoids redundant writes that wake every listener
 * and force costly re-reads/re-sorts.
 */
data class PublicProfileCountsSnapshot(
    val savedCount: Int,
    val watchingCount: Int,
    val completedCount: Int,
    val watchedEpisodesCount: Int,
    val recentActivityTitle: String,
    val recentActivityDetail: String,
    val totalWatchMinutes: Int,
    val genreStats: List<GenreStatEntry>,
) {
    fun hasMeaningfulDifference(other: PublicProfileCountsSnapshot?): Boolean {
        if (other == null) return true
        return savedCount != other.savedCount ||
            watchingCount != other.watchingCount ||
            completedCount != other.completedCount ||
            watchedEpisodesCount != other.watchedEpisodesCount ||
            recentActivityTitle != other.recentActivityTitle ||
            recentActivityDetail != other.recentActivityDetail ||
            totalWatchMinutes != other.totalWatchMinutes ||
            normalizeGenres(genreStats) != normalizeGenres(other.genreStats)
    }

    private fun normalizeGenres(list: List<GenreStatEntry>): List<Triple<String, Int, Int>> =
        list.take(6).map { Triple(it.genre.take(32), it.count.coerceAtLeast(0), it.percentage.coerceIn(0, 100)) }

    companion object {
        fun fromProfile(profile: PublicUserProfile): PublicProfileCountsSnapshot =
            PublicProfileCountsSnapshot(
                savedCount = profile.savedCount,
                watchingCount = profile.watchingCount,
                completedCount = profile.completedCount,
                watchedEpisodesCount = profile.watchedEpisodesCount,
                recentActivityTitle = profile.recentActivityTitle,
                recentActivityDetail = profile.recentActivityDetail,
                totalWatchMinutes = profile.totalWatchMinutes,
                genreStats = profile.genreStats,
            )
    }
}

/**
 * Diff helper for `public_library` documents so `syncFullPublicLibrary` only writes changed items.
 */
data class PublicLibraryItemDigest(
    val title: String,
    val categoryId: Long,
    val categoryName: String,
    val posterUrl: String,
    val score: Double?,
    val episodesCount: Long,
    val watchStatus: String,
    val lastWatchedEpisode: Long,
) {
    fun matches(other: PublicLibraryItemDigest): Boolean {
        val scoreEqual = when {
            score == null && other.score == null -> true
            score != null && other.score != null -> kotlin.math.abs(score - other.score) < 0.0001
            else -> false
        }
        return title == other.title &&
            categoryId == other.categoryId &&
            categoryName == other.categoryName &&
            posterUrl == other.posterUrl &&
            scoreEqual &&
            episodesCount == other.episodesCount &&
            watchStatus == other.watchStatus &&
            lastWatchedEpisode == other.lastWatchedEpisode
    }

    companion object {
        fun fromSavedEntity(entity: SavedAnimeEntity): PublicLibraryItemDigest =
            PublicLibraryItemDigest(
                title = entity.title.ifBlank { entity.slug }.take(240),
                categoryId = entity.categoryId.toLong().coerceIn(0L, 20L),
                categoryName = entity.categoryName.take(60),
                posterUrl = entity.posterUrl.take(600),
                score = entity.score?.takeIf { !it.isNaN() && it in 0.0..10.0 },
                episodesCount = entity.episodesCount.toLong().coerceIn(0L, 10_000L),
                watchStatus = WatchStatus.fromName(entity.watchStatus).name,
                lastWatchedEpisode = entity.lastWatchedEpisode.toLong().coerceIn(0L, 10_000L),
            )
    }
}

/**
 * Compact, JSON-serializable queue of dirty entity keys awaiting batched Firestore upload.
 * Only lightweight IDs/keys are persisted in DataStore — actual payloads are always read
 * from Room at flush time, guaranteeing the latest state is coalesced into a single write.
 */
@Serializable
data class PendingSyncQueueSnapshot(
    val savedUpserts: Set<String> = emptySet(),
    val savedDeletes: Map<String, Long> = emptyMap(),
    val historyUpserts: Set<String> = emptySet(),
    val historyDeletes: Map<String, Long> = emptyMap(),
    val sessionKeys: Set<String> = emptySet(),
    val tombstoneDeletes: Set<String> = emptySet(),
    val publicLibraryUpserts: Set<String> = emptySet(),
    val publicLibraryDeletes: Set<String> = emptySet(),
    val publicProfileCountsDirty: Boolean = false,
    val settingsDirty: Boolean = false,
    val clearSavedAnimePending: Boolean = false,
    val clearHistoryPending: Boolean = false,
    val lastEnqueuedAtMs: Long = 0L,
) {
    val totalPendingCount: Int
        get() = savedUpserts.size +
            savedDeletes.size +
            historyUpserts.size +
            historyDeletes.size +
            sessionKeys.size +
            tombstoneDeletes.size +
            publicLibraryUpserts.size +
            publicLibraryDeletes.size +
            (if (publicProfileCountsDirty) 1 else 0) +
            (if (settingsDirty) 1 else 0) +
            (if (clearSavedAnimePending) 1 else 0) +
            (if (clearHistoryPending) 1 else 0)

    val isEmpty: Boolean
        get() = totalPendingCount == 0

    fun enqueueSavedUpsert(
        slug: String,
        clearTombstone: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): PendingSyncQueueSnapshot {
        if (slug.isBlank()) return this
        val tombstoneKey = SyncTombstoneEntity.keyFor(SyncTombstoneEntity.TYPE_SAVED_ANIME, slug)
        return copy(
            savedUpserts = savedUpserts + slug,
            savedDeletes = savedDeletes - slug,
            publicLibraryUpserts = publicLibraryUpserts + slug,
            publicLibraryDeletes = publicLibraryDeletes - slug,
            tombstoneDeletes = if (clearTombstone) tombstoneDeletes + tombstoneKey else tombstoneDeletes,
            publicProfileCountsDirty = true,
            lastEnqueuedAtMs = nowMs,
        )
    }

    fun enqueueSavedDelete(
        slug: String,
        deletedAtMs: Long,
    ): PendingSyncQueueSnapshot {
        if (slug.isBlank()) return this
        val tombstoneKey = SyncTombstoneEntity.keyFor(SyncTombstoneEntity.TYPE_SAVED_ANIME, slug)
        return copy(
            savedUpserts = savedUpserts - slug,
            savedDeletes = savedDeletes + (slug to deletedAtMs),
            publicLibraryUpserts = publicLibraryUpserts - slug,
            publicLibraryDeletes = publicLibraryDeletes + slug,
            tombstoneDeletes = tombstoneDeletes - tombstoneKey,
            publicProfileCountsDirty = true,
            lastEnqueuedAtMs = deletedAtMs,
        )
    }

    fun enqueueClearSavedAnime(
        deletedSlugs: List<String>,
        deletedAtMs: Long,
    ): PendingSyncQueueSnapshot {
        val nextDeletes = savedDeletes.toMutableMap()
        val nextTombstoneDeletes = tombstoneDeletes.toMutableSet()
        deletedSlugs.filter { it.isNotBlank() }.forEach { slug ->
            nextDeletes[slug] = deletedAtMs
            nextTombstoneDeletes.remove(SyncTombstoneEntity.keyFor(SyncTombstoneEntity.TYPE_SAVED_ANIME, slug))
        }
        return copy(
            savedUpserts = emptySet(),
            savedDeletes = nextDeletes,
            publicLibraryUpserts = emptySet(),
            publicLibraryDeletes = publicLibraryDeletes + deletedSlugs.filter { it.isNotBlank() },
            tombstoneDeletes = nextTombstoneDeletes,
            clearSavedAnimePending = true,
            publicProfileCountsDirty = true,
            lastEnqueuedAtMs = deletedAtMs,
        )
    }

    fun enqueueHistoryUpsert(
        entryKey: String,
        clearTombstone: Boolean,
        markProfileDirty: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
    ): PendingSyncQueueSnapshot {
        if (entryKey.isBlank()) return this
        val tombstoneKey = SyncTombstoneEntity.keyFor(SyncTombstoneEntity.TYPE_WATCH_HISTORY, entryKey)
        return copy(
            historyUpserts = historyUpserts + entryKey,
            historyDeletes = historyDeletes - entryKey,
            tombstoneDeletes = if (clearTombstone) tombstoneDeletes + tombstoneKey else tombstoneDeletes,
            publicProfileCountsDirty = publicProfileCountsDirty || markProfileDirty,
            lastEnqueuedAtMs = nowMs,
        )
    }

    fun enqueueHistoryDelete(
        entryKey: String,
        deletedAtMs: Long,
    ): PendingSyncQueueSnapshot {
        if (entryKey.isBlank()) return this
        val tombstoneKey = SyncTombstoneEntity.keyFor(SyncTombstoneEntity.TYPE_WATCH_HISTORY, entryKey)
        return copy(
            historyUpserts = historyUpserts - entryKey,
            historyDeletes = historyDeletes + (entryKey to deletedAtMs),
            tombstoneDeletes = tombstoneDeletes - tombstoneKey,
            publicProfileCountsDirty = true,
            lastEnqueuedAtMs = deletedAtMs,
        )
    }

    fun enqueueClearHistory(
        deletedKeys: List<String>,
        deletedAtMs: Long,
    ): PendingSyncQueueSnapshot {
        val nextDeletes = historyDeletes.toMutableMap()
        val nextTombstoneDeletes = tombstoneDeletes.toMutableSet()
        deletedKeys.filter { it.isNotBlank() }.forEach { key ->
            nextDeletes[key] = deletedAtMs
            nextTombstoneDeletes.remove(SyncTombstoneEntity.keyFor(SyncTombstoneEntity.TYPE_WATCH_HISTORY, key))
        }
        return copy(
            historyUpserts = emptySet(),
            historyDeletes = nextDeletes,
            sessionKeys = emptySet(),
            tombstoneDeletes = nextTombstoneDeletes,
            clearHistoryPending = true,
            publicProfileCountsDirty = true,
            lastEnqueuedAtMs = deletedAtMs,
        )
    }

    fun enqueuePlaybackSession(
        sessionKey: String,
        nowMs: Long = System.currentTimeMillis(),
    ): PendingSyncQueueSnapshot {
        if (sessionKey.isBlank()) return this
        return copy(
            sessionKeys = sessionKeys + sessionKey,
            publicProfileCountsDirty = true,
            lastEnqueuedAtMs = nowMs,
        )
    }

    fun enqueueSettings(nowMs: Long = System.currentTimeMillis()): PendingSyncQueueSnapshot =
        copy(settingsDirty = true, lastEnqueuedAtMs = nowMs)

    fun encode(): String = json.encodeToString(this)

    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
        }

        fun decode(raw: String?): PendingSyncQueueSnapshot {
            if (raw.isNullOrBlank()) return PendingSyncQueueSnapshot()
            return runCatching { json.decodeFromString<PendingSyncQueueSnapshot>(raw) }
                .getOrDefault(PendingSyncQueueSnapshot())
        }
    }
}

/**
 * Pure planning helper for Firestore `WriteBatch` operations.
 * Respects a conservative batch ceiling (<= 400 ops, well below Firestore's 500 hard limit).
 */
sealed interface FirestoreBatchOp {
    data class UpsertSaved(val entity: SavedAnimeEntity, val knownExists: Boolean?) : FirestoreBatchOp
    data class DeleteSaved(val slug: String) : FirestoreBatchOp
    data class UpsertHistory(val entity: WatchHistoryEntity, val knownExists: Boolean?) : FirestoreBatchOp
    data class DeleteHistory(val entryKey: String) : FirestoreBatchOp
    data class UpsertSession(val entity: PlaybackSessionEntity, val knownExists: Boolean?) : FirestoreBatchOp
    data class UpsertTombstone(val entity: SyncTombstoneEntity, val knownExists: Boolean?) : FirestoreBatchOp
    data class DeleteTombstone(val entityType: String, val entityKey: String) : FirestoreBatchOp
    data class UpsertPublicLibrary(val entity: SavedAnimeEntity, val knownExists: Boolean?) : FirestoreBatchOp
    data class DeletePublicLibrary(val slug: String) : FirestoreBatchOp
}

object FirestoreBatchPlanner {
    const val DEFAULT_MAX_OPS_PER_BATCH = 400

    fun chunkOperations(
        operations: List<FirestoreBatchOp>,
        maxOpsPerBatch: Int = DEFAULT_MAX_OPS_PER_BATCH,
    ): List<List<FirestoreBatchOp>> {
        if (operations.isEmpty()) return emptyList()
        val safeMax = maxOpsPerBatch.coerceIn(1, 450)
        return operations.chunked(safeMax)
    }
}

/**
 * Lightweight in-memory telemetry counters for verifying Firestore operation reductions in tests
 * and local debug diagnostics (zero network transmission, zero third-party telemetry).
 */
class SyncTelemetryCounters {
    private val enqueuedTicks = AtomicLong(0L)
    private val skippedUnchangedSaved = AtomicLong(0L)
    private val skippedTombstoneDeletes = AtomicLong(0L)
    private val skippedProfileUpdates = AtomicLong(0L)
    private val committedBatches = AtomicLong(0L)
    private val committedOps = AtomicLong(0L)

    fun recordEnqueuedTick() { enqueuedTicks.incrementAndGet() }
    fun recordSkippedUnchangedSaved() { skippedUnchangedSaved.incrementAndGet() }
    fun recordSkippedTombstoneDelete() { skippedTombstoneDeletes.incrementAndGet() }
    fun recordSkippedProfileUpdate() { skippedProfileUpdates.incrementAndGet() }
    fun recordCommittedBatch(opsCount: Int) {
        committedBatches.incrementAndGet()
        committedOps.addAndGet(opsCount.toLong().coerceAtLeast(0L))
    }

    fun snapshot(): Snapshot = Snapshot(
        enqueuedTicks = enqueuedTicks.get(),
        skippedUnchangedSaved = skippedUnchangedSaved.get(),
        skippedTombstoneDeletes = skippedTombstoneDeletes.get(),
        skippedProfileUpdates = skippedProfileUpdates.get(),
        committedBatches = committedBatches.get(),
        committedOps = committedOps.get(),
    )

    fun reset() {
        enqueuedTicks.set(0L)
        skippedUnchangedSaved.set(0L)
        skippedTombstoneDeletes.set(0L)
        skippedProfileUpdates.set(0L)
        committedBatches.set(0L)
        committedOps.set(0L)
    }

    data class Snapshot(
        val enqueuedTicks: Long,
        val skippedUnchangedSaved: Long,
        val skippedTombstoneDeletes: Long,
        val skippedProfileUpdates: Long,
        val committedBatches: Long,
        val committedOps: Long,
    )
}

/**
 * Helper to determine if a saved anime library record truly changed after a watch-progress tick.
 * Prevents unconditional Room writes + Firestore sync pushes every 5 seconds during playback.
 */
fun shouldUpdateSavedAnimeAfterProgress(
    currentWatchStatus: String,
    currentLastWatchedEpisode: Int,
    nextWatchStatus: String,
    nextLastWatchedEpisode: Int,
): Boolean = currentWatchStatus != nextWatchStatus || currentLastWatchedEpisode != nextLastWatchedEpisode
