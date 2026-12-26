package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.network.AnimeAv1HttpClient
import com.example.data.local.KoriDatabase
import com.example.data.player.ServerPrewarmEngine
import com.example.data.remote.firebase.mergePointClaimsWithDeltas
import com.example.data.remote.firebase.planTombstoneAwareMerge
import com.example.data.repository.resolveEpisodeCompletedState
import com.example.data.scraper.AnimeAv1RemoteDataSource
import com.example.domain.model.AnimeProviderId
import com.example.domain.model.AudioTrackType
import com.example.domain.model.PendingPointClaimDelta
import com.example.domain.model.PointClaimsState
import com.example.domain.model.PreparedServerEntry
import com.example.domain.model.ResolvedPlayback
import com.example.domain.model.ServerHealthState
import com.example.domain.model.VideoSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BugFixesRegressionTest {

    // --- 1. resolveEpisodeCompletedState ---

    @Test
    fun `completed episode stays completed when rewatched or rewound`() {
        assertTrue(resolveEpisodeCompletedState(existingCompleted = true, positionMs = 0L, durationMs = 1_440_000L))
        assertTrue(resolveEpisodeCompletedState(existingCompleted = true, positionMs = 10_000L, durationMs = 1_440_000L))
        assertTrue(resolveEpisodeCompletedState(existingCompleted = true, positionMs = 0L, durationMs = 0L))
        assertTrue(resolveEpisodeCompletedState(existingCompleted = true, positionMs = 500L, durationMs = -1L))
    }

    @Test
    fun `incomplete episode completes only at or above 85 percent`() {
        val duration = 1_000_000L
        assertFalse(resolveEpisodeCompletedState(existingCompleted = false, positionMs = 849_999L, durationMs = duration))
        assertTrue(resolveEpisodeCompletedState(existingCompleted = false, positionMs = 850_000L, durationMs = duration))
        assertTrue(resolveEpisodeCompletedState(existingCompleted = false, positionMs = 1_200_000L, durationMs = duration))
        assertFalse(resolveEpisodeCompletedState(existingCompleted = false, positionMs = 500_000L, durationMs = 0L))
    }

    // --- 2. resolveImageReferer ---

    @Test
    fun `resolveImageReferer scopes referer strictly to known providers and custom mirror`() {
        val defaultAv1 = "${AnimeProviderId.ANIMEAV1.baseUrl.trimEnd('/')}/"
        val customMirror = "https://mirror.animeav1-alt.example/"

        assertEquals(defaultAv1, resolveImageReferer("animeav1.com", defaultAv1))
        assertEquals(customMirror, resolveImageReferer("mirror.animeav1-alt.example", customMirror))
        assertEquals(
            "${AnimeProviderId.TIOANIME.baseUrl.trimEnd('/')}/",
            resolveImageReferer("tioanime.com", customMirror),
        )
        assertEquals(
            "${AnimeProviderId.MONOSCHINOS.baseUrl.trimEnd('/')}/",
            resolveImageReferer("monoschinos2.com", customMirror),
        )

        assertNull(resolveImageReferer("cdn.unrelated-host.example", customMirror))
        assertNull(resolveImageReferer("img.myanimelist.net", defaultAv1))
        assertNull(resolveImageReferer("", defaultAv1))
        assertNull(resolveImageReferer("   ", defaultAv1))
        assertNull(resolveImageReferer(null, defaultAv1))
    }

    // --- 3. planTombstoneAwareMerge ---

    private data class SimpleSyncItem(val key: String, val updatedAt: Long)

    @Test
    fun `remote tombstone deletes stale local item without reuploading`() {
        val plan = planTombstoneAwareMerge(
            localItems = listOf(SimpleSyncItem("frieren", 1_000L)),
            remoteItems = emptyList<SimpleSyncItem>(),
            tombstones = mapOf("frieren" to 2_000L),
            pushLocalData = true,
            localKeyOf = { it.key },
            remoteKeyOf = { it.key },
            localUpdatedAtOf = { it.updatedAt },
            remoteUpdatedAtOf = { it.updatedAt },
        )
        assertEquals(listOf("frieren"), plan.toDeleteLocalKeys)
        assertTrue(plan.toUpsertRemote.isEmpty())
        assertTrue(plan.toUpsertLocal.isEmpty())
        assertTrue(plan.staleTombstonesToDelete.isEmpty())
    }

    @Test
    fun `local tombstone deletes stale remote item instead of restoring it`() {
        val plan = planTombstoneAwareMerge(
            localItems = emptyList<SimpleSyncItem>(),
            remoteItems = listOf(SimpleSyncItem("dandadan", 1_500L)),
            tombstones = mapOf("dandadan" to 2_500L),
            pushLocalData = true,
            localKeyOf = { it.key },
            remoteKeyOf = { it.key },
            localUpdatedAtOf = { it.updatedAt },
            remoteUpdatedAtOf = { it.updatedAt },
        )
        assertEquals(listOf("dandadan"), plan.toDeleteRemoteKeys)
        assertTrue(plan.toUpsertLocal.isEmpty())
        assertTrue(plan.staleTombstonesToDelete.isEmpty())
    }

    @Test
    fun `offline created item without tombstone uploads and newer readd clears stale tombstone`() {
        val plan = planTombstoneAwareMerge(
            localItems = listOf(
                SimpleSyncItem("new-offline", 3_000L),
                SimpleSyncItem("readded", 5_000L),
            ),
            remoteItems = listOf(
                SimpleSyncItem("readded", 1_000L),
            ),
            tombstones = mapOf("readded" to 2_000L),
            pushLocalData = true,
            localKeyOf = { it.key },
            remoteKeyOf = { it.key },
            localUpdatedAtOf = { it.updatedAt },
            remoteUpdatedAtOf = { it.updatedAt },
        )
        assertEquals(listOf("new-offline", "readded"), plan.toUpsertRemote.map { it.key }.sorted())
        assertEquals(listOf("readded"), plan.staleTombstonesToDelete)
        assertTrue(plan.toDeleteLocalKeys.isEmpty())
        assertTrue(plan.toDeleteRemoteKeys.isEmpty())
    }

    // --- 4. mergePointClaimsWithDeltas ---

    @Test
    fun `disjoint offline point claims across two devices sum without losing points`() {
        val remote = PointClaimsState(
            claimedEpisodeKeys = setOf("ep_a_1"),
            dailyDateKey = "2026-12-26",
            dailyEarnedPoints = 20,
            lifetimeEarnedPoints = 100,
        )
        val local = PointClaimsState(
            claimedEpisodeKeys = setOf("ep_b_1"),
            dailyDateKey = "2026-12-26",
            dailyEarnedPoints = 15,
            lifetimeEarnedPoints = 95,
        )
        val delta = PendingPointClaimDelta(
            kind = PendingPointClaimDelta.KIND_EPISODE,
            claimKey = "ep_b_1",
            points = 15,
            dateKey = "2026-12-26",
        )
        val result = mergePointClaimsWithDeltas(
            remoteClaims = remote,
            localClaims = local,
            guestClaims = null,
            localPendingDeltas = listOf(delta),
        )
        assertEquals(115, result.mergedState.lifetimeEarnedPoints)
        assertEquals(35, result.mergedState.dailyEarnedPoints)
        assertEquals(setOf("ep_a_1", "ep_b_1"), result.mergedState.claimedEpisodeKeys)
        assertEquals(setOf(delta.compositeId), result.acknowledgedDeltaIds)
    }

    @Test
    fun `duplicate claim key is not double counted and mixed deltas add only new keys`() {
        val remote = PointClaimsState(
            claimedEpisodeKeys = setOf("ep_dup"),
            dailyDateKey = "2026-12-26",
            dailyEarnedPoints = 20,
            lifetimeEarnedPoints = 50,
        )
        val local = PointClaimsState(
            claimedEpisodeKeys = setOf("ep_dup", "ep_new"),
            claimedSavedSlugs = setOf("frieren"),
            dailyDateKey = "2026-12-26",
            dailyEarnedPoints = 35,
            lifetimeEarnedPoints = 65,
        )
        val dupDelta = PendingPointClaimDelta(
            kind = PendingPointClaimDelta.KIND_EPISODE,
            claimKey = "ep_dup",
            points = 10,
            dateKey = "2026-12-26",
        )
        val newDelta = PendingPointClaimDelta(
            kind = PendingPointClaimDelta.KIND_EPISODE,
            claimKey = "ep_new",
            points = 10,
            dateKey = "2026-12-26",
        )
        val oldDayDelta = PendingPointClaimDelta(
            kind = PendingPointClaimDelta.KIND_SAVED,
            claimKey = "frieren",
            points = 5,
            dateKey = "2026-12-25",
        )
        val result = mergePointClaimsWithDeltas(
            remoteClaims = remote,
            localClaims = local,
            guestClaims = null,
            localPendingDeltas = listOf(dupDelta, newDelta, oldDayDelta),
        )
        // lifetime adds ep_new (10) + frieren (5) = 65, never double-counting ep_dup
        assertEquals(65, result.mergedState.lifetimeEarnedPoints)
        // daily adds only ep_new (10) because oldDayDelta is from 2026-12-25;
        // maxOf(20 + 10, 35) keeps local 35 safely without exceeding or dropping points
        assertEquals(35, result.mergedState.dailyEarnedPoints)
        assertEquals(
            setOf(dupDelta.compositeId, newDelta.compositeId, oldDayDelta.compositeId),
            result.acknowledgedDeltaIds,
        )
    }

    @Test
    fun `legacy empty pending deltas preserves maxOf and key union`() {
        val remote = PointClaimsState(
            claimedCompletedSlugs = setOf("slug-a"),
            dailyDateKey = "2026-12-26",
            dailyEarnedPoints = 40,
            lifetimeEarnedPoints = 200,
        )
        val local = PointClaimsState(
            claimedCompletedSlugs = setOf("slug-b"),
            dailyDateKey = "2026-12-26",
            dailyEarnedPoints = 25,
            lifetimeEarnedPoints = 180,
        )
        val result = mergePointClaimsWithDeltas(
            remoteClaims = remote,
            localClaims = local,
            guestClaims = null,
            localPendingDeltas = emptyList(),
        )
        assertEquals(200, result.mergedState.lifetimeEarnedPoints)
        assertEquals(40, result.mergedState.dailyEarnedPoints)
        assertEquals(setOf("slug-a", "slug-b"), result.mergedState.claimedCompletedSlugs)
        assertTrue(result.acknowledgedDeltaIds.isEmpty())
    }

    @Test
    fun `different day key delta does not inflate current day counter`() {
        val remote = PointClaimsState(
            claimedEpisodeKeys = setOf("ep_today"),
            dailyDateKey = "2026-12-26",
            dailyEarnedPoints = 10,
            lifetimeEarnedPoints = 100,
        )
        val local = PointClaimsState(
            claimedEpisodeKeys = setOf("ep_yesterday"),
            dailyDateKey = "2026-12-25",
            dailyEarnedPoints = 50,
            lifetimeEarnedPoints = 60,
        )
        val yesterdayDelta = PendingPointClaimDelta(
            kind = PendingPointClaimDelta.KIND_EPISODE,
            claimKey = "ep_yesterday",
            points = 10,
            dateKey = "2026-12-25",
        )
        val result = mergePointClaimsWithDeltas(
            remoteClaims = remote,
            localClaims = local,
            guestClaims = null,
            localPendingDeltas = listOf(yesterdayDelta),
        )
        assertEquals("2026-12-26", result.mergedState.dailyDateKey)
        assertEquals(10, result.mergedState.dailyEarnedPoints)
        assertEquals(110, result.mergedState.lifetimeEarnedPoints)
    }

    // --- 5. ServerPrewarmEngine ---

    @Test
    fun `cancelling active episode remaining probes never caches partial probing list`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, KoriDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val http = AnimeAv1HttpClient(context)
            val remote = AnimeAv1RemoteDataSource(http)
            val firstResolved = CompletableDeferred<Unit>()
            val secondGate = CompletableDeferred<Unit>()
            val engine = ServerPrewarmEngine(
                remote = remote,
                dao = db.koriDao(),
                sourceResolver = { _, source, score ->
                    if (source.server == "FastServer") {
                        firstResolved.complete(Unit)
                        PreparedServerEntry(
                            source = source,
                            playback = ResolvedPlayback.WebEmbed(source.url, emptyMap(), source),
                            healthState = ServerHealthState.EMBED_READY,
                            healthScore = score,
                        )
                    } else {
                        secondGate.await()
                        PreparedServerEntry(
                            source = source,
                            playback = ResolvedPlayback.WebEmbed(source.url, emptyMap(), source),
                            healthState = ServerHealthState.EMBED_READY,
                            healthScore = score,
                        )
                    }
                },
            )

            val sources = listOf(
                VideoSource(server = "FastServer", url = "https://fast.example/embed/1", audioType = AudioTrackType.SUB),
                VideoSource(server = "SlowServer", url = "https://slow.example/embed/1", audioType = AudioTrackType.SUB),
            )
            val updates = mutableListOf<List<PreparedServerEntry>>()
            val job = async {
                try {
                    engine.prepareServersParallel(
                        baseUrl = "https://animeav1.com",
                        slug = "frieren",
                        episodeNumber = 1,
                        audio = AudioTrackType.SUB,
                        sources = sources,
                        preferredServer = "FastServer",
                        providerId = AnimeProviderId.ANIMEAV1,
                        onProgressiveUpdate = { snapshot ->
                            synchronized(updates) { updates.add(snapshot) }
                        },
                    )
                } catch (_: CancellationException) {
                    emptyList()
                }
            }

            firstResolved.await()
            delay(50)
            engine.cancelPendingProbes(
                activeSlug = "frieren",
                activeEpisodeNumber = 1,
                cancelActiveEpisodeRemaining = true,
                providerId = AnimeProviderId.ANIMEAV1,
            )
            job.await()

            val cached = engine.getCachedPrepared(
                slug = "frieren",
                episodeNumber = 1,
                audio = AudioTrackType.SUB,
                preferredServer = "FastServer",
                providerId = AnimeProviderId.ANIMEAV1,
            )
            assertNull("Partial probing result must not be cached", cached)

            val lastSnapshot = synchronized(updates) { updates.lastOrNull().orEmpty() }
            if (lastSnapshot.isNotEmpty()) {
                assertTrue(
                    "Final emitted snapshot after cancellation must not contain PROBING entries",
                    lastSnapshot.none { it.healthState == ServerHealthState.PROBING },
                )
            }
            secondGate.complete(Unit)
            engine.clearMemoryCaches()
        } finally {
            db.close()
        }
    }
}
