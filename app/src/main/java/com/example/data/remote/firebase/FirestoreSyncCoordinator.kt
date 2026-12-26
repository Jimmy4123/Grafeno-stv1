package com.example.data.remote.firebase

import android.content.Context
import android.util.Log
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.example.core.concurrency.AppDispatchers
import com.example.data.local.KoriDao
import com.example.data.local.PlaybackSessionEntity
import com.example.data.local.SavedAnimeEntity
import com.example.data.local.SyncTombstoneEntity
import com.example.data.local.UserPreferencesRepository
import com.example.data.local.WatchHistoryEntity
import com.example.domain.model.HandleValidator
import com.example.domain.model.MediaSourceType
import com.example.domain.model.PendingPointClaimDelta
import com.example.domain.model.PointClaimsState
import com.example.domain.model.ProfileArtworkCatalog
import com.example.domain.model.PublicUserProfile
import com.example.domain.model.WatchStatus
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

sealed interface CloudSyncState {
    data object Idle : CloudSyncState
    data object Syncing : CloudSyncState
    data class Synced(val lastSyncedAtMs: Long, val syncedItemsCount: Int) : CloudSyncState
    data class Error(val message: String) : CloudSyncState
}

data class PendingHandleCollision(
    val uid: String,
    val attemptedHandle: String,
    val draftProfile: PublicUserProfile,
    val suggestions: List<String>,
)

internal fun requireLocalCleanupSessionMatch(activeUid: String?, requestedUid: String?) {
    check(activeUid == null || activeUid == requestedUid) {
        "La sesión activa cambió; no se limpiarán datos locales de otra cuenta."
    }
}

class FirestoreSyncCoordinator(
    private val firestoreRepo: FirestoreSyncRepository,
    private val dao: KoriDao,
    private val preferences: UserPreferencesRepository,
    private val auth: FirebaseAuth = Firebase.auth,
    private val communityRepo: CommunityProfileRepository? = null,
    context: Context? = null,
) {
    companion object {
        private const val MAX_PROVISION_ATTEMPTS = 3
        private const val TOMBSTONE_RETENTION_MS = 90L * 24L * 60L * 60L * 1000L
        const val PERIODIC_FLUSH_INTERVAL_MS = 30L * 60L * 1000L
        private const val SIGN_OUT_FLUSH_TIMEOUT_MS = 5_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + AppDispatchers.io)
    private val sessionMutex = Mutex()
    private val queueMutex = Mutex()
    private val flushMutex = Mutex()

    private val _syncState = MutableStateFlow<CloudSyncState>(CloudSyncState.Idle)
    val syncState: StateFlow<CloudSyncState> = _syncState.asStateFlow()

    private val _pendingHandleCollision = MutableStateFlow<PendingHandleCollision?>(null)
    val pendingHandleCollision: StateFlow<PendingHandleCollision?> = _pendingHandleCollision.asStateFlow()

    private val _pendingSyncCount = MutableStateFlow(0)
    val pendingSyncCount: StateFlow<Int> = _pendingSyncCount.asStateFlow()

    private val _lastSyncedAtMs = MutableStateFlow<Long?>(null)
    val lastSyncedAtMs: StateFlow<Long?> = _lastSyncedAtMs.asStateFlow()

    val telemetry = SyncTelemetryCounters()

    private var activeUid: String? = null
    private var listenerJobs: List<Job> = emptyList()
    private var periodicFlushJob: Job? = null
    private var knownRemoteSavedSlugs: Set<String> = emptySet()
    private var knownRemoteHistoryKeys: Set<String> = emptySet()
    private var knownRemoteSessionKeys: Set<String> = emptySet()
    private var knownRemoteTombstoneKeys: Set<String> = emptySet()
    private var lastUploadedProfileSnapshot: PublicProfileCountsSnapshot? = null
    private var cachedOwnPublicProfile: PublicUserProfile? = null
    private var pendingQueue: PendingSyncQueueSnapshot = PendingSyncQueueSnapshot()
    private var pendingQueueLoadedForUid: String? = null
    private val provisionAttempts = mutableMapOf<String, Int>()

    init {
        val connectivityManager =
            context?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        connectivityManager?.registerNetworkCallback(
            NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build(),
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val uid = activeUid ?: auth.currentUser?.uid ?: return
                    scope.launch {
                        flushPendingSyncInternal(uid = uid, reason = "network_restored")
                    }
                }
            },
        )
    }

    private suspend fun ensureQueueLoadedLocked(uid: String) {
        if (pendingQueueLoadedForUid == uid) return
        val raw = preferences.getPendingSyncQueueJson(uid)
        pendingQueue = PendingSyncQueueSnapshot.decode(raw)
        pendingQueueLoadedForUid = uid
        _pendingSyncCount.value = pendingQueue.totalPendingCount
    }

    private suspend fun updateQueue(
        uid: String,
        transform: (PendingSyncQueueSnapshot) -> PendingSyncQueueSnapshot,
    ) {
        queueMutex.withLock {
            ensureQueueLoadedLocked(uid)
            val updated = transform(pendingQueue)
            if (updated == pendingQueue) return@withLock
            pendingQueue = updated
            _pendingSyncCount.value = updated.totalPendingCount
            preferences.savePendingSyncQueueJson(
                uid = uid,
                json = if (updated.isEmpty) "" else updated.encode(),
            )
        }
    }

    private fun startPeriodicFlushTimerLocked(uid: String) {
        periodicFlushJob?.cancel()
        periodicFlushJob = scope.launch {
            while (isActive) {
                delay(PERIODIC_FLUSH_INTERVAL_MS)
                if (activeUid != uid) break
                flushPendingSyncInternal(uid = uid, reason = "periodic_30m")
            }
        }
    }

    private fun nextProvisionAttempt(uid: String, reset: Boolean = false): Int {
        if (reset) provisionAttempts.remove(uid)
        val current = provisionAttempts.getOrDefault(uid, 0)
        if (current >= MAX_PROVISION_ATTEMPTS) {
            provisionAttempts[uid] = MAX_PROVISION_ATTEMPTS + 1
            return MAX_PROVISION_ATTEMPTS + 1
        }
        val next = current + 1
        provisionAttempts[uid] = next
        return next
    }

    private fun canProvisionAgain(uid: String): Boolean =
        (provisionAttempts[uid] ?: 0) <= MAX_PROVISION_ATTEMPTS

    fun resetProvisionAttempts(uid: String) {
        provisionAttempts.remove(uid)
    }

    private fun provisionFailure(
        uid: String,
        stage: ProfileProvisionStage,
        operation: String,
        error: Throwable,
    ) {
        val attempt = provisionAttempts[uid] ?: 1
        ProfileProvisionLogger.failure(
            uid = uid,
            stage = stage,
            operation = operation,
            attempt = attempt,
            error = error,
        )
    }

    suspend fun startSession(user: FirebaseUser) {
        val uid = user.uid
        if (uid.isBlank()) return

        sessionMutex.withLock {
            if (activeUid == uid && listenerJobs.any { it.isActive }) {
                return
            }
            stopListenersLocked()
            activeUid = uid
            _syncState.value = CloudSyncState.Syncing

            try {
                if (preferences.isAccountDeletionPending(uid)) {
                    _syncState.value = CloudSyncState.Error(
                        "La eliminación de esta cuenta quedó pendiente. Reanúdala desde Ajustes antes de sincronizar.",
                    )
                    return
                }
                nextProvisionAttempt(uid)
                if (!canProvisionAgain(uid)) {
                    _syncState.value = CloudSyncState.Error(
                        "La provisión alcanzó el límite de reintentos. Inicia la sincronización manualmente.",
                    )
                    return
                }
                preferences.clearLegacyUnscopedUserKeys()
                val previousUid = preferences.getLastSyncedUid()
                val lastScope = preferences.getLastActiveScope()

                // Probe cloud before deciding whether local Room/guest draft belongs to this account.
                // Never treat a network/offline read error as a missing remote profile.
                val remoteProfileResult = firestoreRepo.getUserProfile(uid)
                val remotePublicResult = communityRepo?.getOwnPublicProfileOnce()
                val sameAccount = previousUid == uid
                if (remoteProfileResult.isFailure || remotePublicResult?.isFailure == true) {
                    val failure = remoteProfileResult.exceptionOrNull()
                        ?: remotePublicResult?.exceptionOrNull()
                    if (!sameAccount) {
                        _syncState.value = CloudSyncState.Error(
                            failure?.localizedMessage ?: "Sin conexión para verificar tu cuenta en la nube.",
                        )
                        return
                    }
                    throw failure ?: IllegalStateException("No se pudo leer el perfil remoto.")
                }

                val remoteProfileProbe = remoteProfileResult.getOrNull()
                val remotePublicProbe = remotePublicResult?.getOrNull()
                val isGuestOnboardingNewAccount = lastScope == "guest" &&
                    remoteProfileProbe == null &&
                    remotePublicProbe == null

                if (!sameAccount && !isGuestOnboardingNewAccount) {
                    dao.clearSavedAnime()
                    dao.clearWatchHistory()
                    dao.clearPlaybackSessions()
                }
                if (lastScope == "guest" && !isGuestOnboardingNewAccount) {
                    preferences.clearUserScope("guest")
                }

                preferences.setLastSyncedUid(uid)
                preferences.setLastActiveScope(preferences.scopeKeyFor(uid))

                performInitialMerge(
                    user = user,
                    pushLocalData = sameAccount || isGuestOnboardingNewAccount,
                    isGuestOnboardingNewAccount = isGuestOnboardingNewAccount,
                    prefetchedProfile = remoteProfileProbe,
                    prefetchedPublicProfile = remotePublicProbe,
                )
                attachRealtimeListenersLocked(uid)
                startPeriodicFlushTimerLocked(uid)
                scope.launch { flushPendingSyncInternal(uid = uid, reason = "session_start") }

                val savedCount = dao.observeSavedAnime().first().size
                val now = System.currentTimeMillis()
                _lastSyncedAtMs.value = now
                _syncState.value = CloudSyncState.Synced(
                    lastSyncedAtMs = now,
                    syncedItemsCount = savedCount,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _syncState.value = CloudSyncState.Error(
                    e.localizedMessage ?: "No se pudo sincronizar con la nube.",
                )
            }
        }
    }

    suspend fun syncNow() {
        val user = auth.currentUser ?: return
        if (preferences.isAccountDeletionPending(user.uid)) return
        flushPendingSyncInternal(uid = user.uid, reason = "manual_sync_preflush")
        sessionMutex.withLock {
            if (preferences.isAccountDeletionPending(user.uid)) return@withLock
            nextProvisionAttempt(user.uid, reset = true)
            _syncState.value = CloudSyncState.Syncing
            try {
                performInitialMerge(
                    user = user,
                    pushLocalData = true,
                    isGuestOnboardingNewAccount = false,
                )
                val savedCount = dao.observeSavedAnime().first().size
                val now = System.currentTimeMillis()
                _lastSyncedAtMs.value = now
                _syncState.value = CloudSyncState.Synced(
                    lastSyncedAtMs = now,
                    syncedItemsCount = savedCount,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _syncState.value = CloudSyncState.Error(
                    e.localizedMessage ?: "Error al sincronizar.",
                )
            }
        }
    }

    /**
     * Flushes any coalesced dirty keys to Firestore before FirebaseAuth sign-out invalidates the token.
     */
    suspend fun flushPendingSyncBeforeSignOut() {
        val uid = activeUid ?: auth.currentUser?.uid ?: return
        withTimeoutOrNull(SIGN_OUT_FLUSH_TIMEOUT_MS) {
            flushPendingSyncInternal(uid = uid, reason = "sign_out")
        }
    }

    suspend fun flushPendingSync(reason: String = "manual"): Result<Int> {
        val uid = activeUid ?: auth.currentUser?.uid ?: return Result.success(0)
        return flushPendingSyncInternal(uid = uid, reason = reason)
    }

    fun flushPendingSyncAsync(reason: String = "lifecycle") {
        val uid = activeUid ?: auth.currentUser?.uid ?: return
        scope.launch {
            flushPendingSyncInternal(uid = uid, reason = reason)
        }
    }

    suspend fun prepareForSignOut() {
        // Attempt final flush before wiping local Room/DataStore if auth token is still active.
        val uidBeforeFlush = activeUid ?: auth.currentUser?.uid
        if (uidBeforeFlush != null && auth.currentUser?.uid == uidBeforeFlush) {
            withTimeoutOrNull(SIGN_OUT_FLUSH_TIMEOUT_MS) {
                flushPendingSyncInternal(uid = uidBeforeFlush, reason = "prepare_sign_out")
            }
        }
        sessionMutex.withLock {
            val uidBefore = activeUid ?: preferences.getLastSyncedUid()
            periodicFlushJob?.cancel()
            periodicFlushJob = null
            stopListenersLocked()
            activeUid = null
            knownRemoteSavedSlugs = emptySet()
            knownRemoteHistoryKeys = emptySet()
            knownRemoteSessionKeys = emptySet()
            knownRemoteTombstoneKeys = emptySet()
            lastUploadedProfileSnapshot = null
            cachedOwnPublicProfile = null
            queueMutex.withLock {
                pendingQueue = PendingSyncQueueSnapshot()
                pendingQueueLoadedForUid = null
                _pendingSyncCount.value = 0
            }
            _pendingHandleCollision.value = null
            preferences.setLastSyncedUid(null)
            preferences.setLastActiveScope(null)
            preferences.clearUserScope(uidBefore)
            if (uidBefore != null) preferences.clearPendingCloudSync(uidBefore)
            dao.clearSavedAnime()
            dao.clearWatchHistory()
            dao.clearPlaybackSessions()
            dao.clearSearchHistory()
            dao.clearSyncTombstones()
            _lastSyncedAtMs.value = null
            _syncState.value = CloudSyncState.Idle
        }
    }

    suspend fun stopSessionListeners() {
        sessionMutex.withLock {
            stopListenersLocked()
            activeUid = null
        }
    }

    fun stopSessionListenersAsync(expectedUserId: String? = null) {
        scope.launch {
            sessionMutex.withLock {
                if (expectedUserId != null && activeUid != expectedUserId) {
                    return@withLock
                }
                stopListenersLocked()
                activeUid = null
            }
        }
    }

    suspend fun deleteAccountData(userId: String): Result<Unit> =
        sessionMutex.withLock {
            stopListenersLocked()
            activeUid = null
            knownRemoteSavedSlugs = emptySet()
            knownRemoteHistoryKeys = emptySet()
            _pendingHandleCollision.value = null
            _syncState.value = CloudSyncState.Idle
            preferences.clearPendingCloudSync(userId)
            firestoreRepo.deleteAllUserCloudData(userId)
        }

    suspend fun wipeLocalAccountData(userIdOrGuest: String?) {
        sessionMutex.withLock {
            val requestedUid = userIdOrGuest?.takeIf { it.isNotBlank() && it != "guest" }
            requireLocalCleanupSessionMatch(activeUid, requestedUid)
            stopListenersLocked()
            activeUid = null
            knownRemoteSavedSlugs = emptySet()
            knownRemoteHistoryKeys = emptySet()
            _pendingHandleCollision.value = null
            preferences.wipeAllAccountLocalData(userIdOrGuest)
            if (!userIdOrGuest.isNullOrBlank()) preferences.clearPendingCloudSync(userIdOrGuest)
            dao.clearSavedAnime()
            dao.clearWatchHistory()
            dao.clearPlaybackSessions()
            dao.clearSearchHistory()
            dao.clearSyncTombstones()
            _syncState.value = CloudSyncState.Idle
        }
    }

    suspend fun checkHandleAvailability(rawHandle: String, excludeUid: String? = null): Result<Boolean> {
        val repo = communityRepo ?: return Result.failure(IllegalStateException("Repositorio no disponible."))
        return repo.checkHandleAvailability(rawHandle, excludeUid)
    }

    suspend fun resolveHandleCollision(chosenHandle: String): Result<PublicUserProfile> {
        val pending = _pendingHandleCollision.value
            ?: return Result.failure(IllegalStateException("No hay conflicto de @usuario pendiente."))
        val repo = communityRepo
            ?: return Result.failure(IllegalStateException("Repositorio no disponible."))
        val normalized = HandleValidator.normalize(chosenHandle)
        val validationError = HandleValidator.validateFormat(normalized)
        if (validationError != null) {
            return Result.failure(IllegalArgumentException(validationError))
        }
        val res = repo.claimProfileAndHandle(
            profile = pending.draftProfile.copy(
                userId = pending.uid,
                handle = normalized,
                handleLower = normalized,
                updatedAtMs = System.currentTimeMillis(),
            ),
            requestedHandle = normalized,
        )
        return res.fold(
            onSuccess = { saved ->
                preferences.saveLocalProfileFor(pending.uid, saved)
                _pendingHandleCollision.value = null
                Result.success(saved)
            },
            onFailure = { error ->
                if (error is HandleAlreadyTakenException) {
                    val refreshed = repo.suggestAvailableHandles(normalized, pending.uid)
                        .getOrDefault(HandleValidator.buildCandidates(normalized, pending.uid))
                    _pendingHandleCollision.value = pending.copy(
                        attemptedHandle = normalized,
                        suggestions = refreshed,
                    )
                }
                Result.failure(error)
            },
        )
    }

    suspend fun dismissHandleCollisionWithAutoAssign(): Result<PublicUserProfile> {
        val pending = _pendingHandleCollision.value
            ?: return Result.failure(IllegalStateException("No hay conflicto de @usuario pendiente."))
        val repo = communityRepo
            ?: return Result.failure(IllegalStateException("Repositorio no disponible."))
        val res = repo.upsertPublicProfile(
            pending.draftProfile.copy(
                userId = pending.uid,
                handle = "",
                handleLower = "",
                updatedAtMs = System.currentTimeMillis(),
            ),
        )
        res.onSuccess { saved ->
            preferences.saveLocalProfileFor(pending.uid, saved)
            _pendingHandleCollision.value = null
        }
        return res
    }

    private suspend fun stopListenersLocked() {
        periodicFlushJob?.cancel()
        periodicFlushJob = null
        listenerJobs.forEach { job ->
            job.cancelAndJoin()
        }
        listenerJobs = emptyList()
    }

    private suspend fun performInitialMerge(
        user: FirebaseUser,
        pushLocalData: Boolean,
        isGuestOnboardingNewAccount: Boolean,
        prefetchedProfile: UserProfileDoc? = null,
        prefetchedPublicProfile: PublicUserProfile? = null,
    ) {
        val uid = user.uid

        // 1. User profile & preferences
        val remoteProfile = prefetchedProfile ?: firestoreRepo.getUserProfile(uid).getOrThrow()
        val localSettings = preferences.settingsFlow.first()
        val localSettingsUpdatedAt = preferences.getSettingsUpdatedAtMs()
        if (remoteProfile == null) {
            firestoreRepo.upsertUserProfile(
                user = user,
                settings = localSettings,
                updatedAtMs = localSettingsUpdatedAt.coerceAtLeast(System.currentTimeMillis()),
            ).getOrThrow()
        } else if (!pushLocalData || remoteProfile.updatedAtMs >= localSettingsUpdatedAt) {
            preferences.applyRemoteSettings(
                remote = remoteProfile.applyToSettings(localSettings),
                remoteUpdatedAtMs = remoteProfile.updatedAtMs,
            )
        } else if (localSettingsUpdatedAt > remoteProfile.updatedAtMs) {
            firestoreRepo.upsertUserProfile(
                user = user,
                settings = localSettings,
                updatedAtMs = localSettingsUpdatedAt,
            ).getOrThrow()
        }
        ProfileProvisionLogger.success(
            uid = uid,
            stage = ProfileProvisionStage.PRIVATE_PROFILE,
            operation = "ensure_private_profile",
            attempt = provisionAttempts[uid] ?: 1,
        )

        // 1b. Merge deletion tombstones (local + remote) before reconciling library/history
        val nowMs = System.currentTimeMillis()
        val pruneCutoffMs = (nowMs - TOMBSTONE_RETENTION_MS).coerceAtLeast(0L)
        dao.pruneSyncTombstonesOlderThan(pruneCutoffMs)
        val remoteTombstonesResult = firestoreRepo.getSyncTombstonesList(uid)
        if (remoteTombstonesResult.isFailure) {
            Log.w(
                "FirestoreSync",
                "getSyncTombstonesList failed for $uid: ${remoteTombstonesResult.exceptionOrNull()?.message}",
            )
        }
        val remoteTombstones = remoteTombstonesResult.getOrDefault(emptyList())
        val localTombstones = dao.getAllSyncTombstones()
        val mergedTombstones = mutableMapOf<String, SyncTombstoneEntity>()
        localTombstones.forEach { local ->
            if (local.deletedAtMs >= pruneCutoffMs) mergedTombstones[local.tombstoneKey] = local
        }
        remoteTombstones.forEach { doc ->
            val remoteEntity = doc.toRoomEntity()
            if (remoteEntity.deletedAtMs < pruneCutoffMs) return@forEach
            val existing = mergedTombstones[remoteEntity.tombstoneKey]
            if (existing == null || remoteEntity.deletedAtMs > existing.deletedAtMs) {
                mergedTombstones[remoteEntity.tombstoneKey] = remoteEntity
            }
        }
        if (mergedTombstones.isNotEmpty()) {
            dao.upsertSyncTombstones(mergedTombstones.values.toList())
        }
        val remoteTombstoneMap = remoteTombstones
            .map { it.toRoomEntity() }
            .associateBy { it.tombstoneKey }
        if (pushLocalData) {
            mergedTombstones.values.forEach { t ->
                val remoteT = remoteTombstoneMap[t.tombstoneKey]
                if (remoteT == null || t.deletedAtMs > remoteT.deletedAtMs) {
                    firestoreRepo.upsertSyncTombstone(t, knownExists = remoteT != null)
                }
            }
        }
        if (remoteTombstones.any { it.deletedAtMs < pruneCutoffMs }) {
            firestoreRepo.deleteSyncTombstonesOlderThan(pruneCutoffMs)
        }
        knownRemoteTombstoneKeys = mergedTombstones.keys.filter { it in remoteTombstoneMap || pushLocalData }.toSet()

        val savedTombstones = mergedTombstones.values
            .filter { it.entityType == SyncTombstoneEntity.TYPE_SAVED_ANIME }
            .associate { it.entityKey to it.deletedAtMs }
        val historyTombstones = mergedTombstones.values
            .filter { it.entityType == SyncTombstoneEntity.TYPE_WATCH_HISTORY }
            .associate { it.entityKey to it.deletedAtMs }

        // 2. Saved anime library (tombstone-aware merge)
        val remoteSaved = firestoreRepo.getSavedAnimeList(uid).getOrThrow()
        val localSaved = dao.observeSavedAnime().first()
        val savedPlan = planTombstoneAwareMerge(
            localItems = localSaved,
            remoteItems = remoteSaved,
            tombstones = savedTombstones,
            pushLocalData = pushLocalData,
            localKeyOf = { it.slug },
            remoteKeyOf = { it.slug },
            localUpdatedAtOf = { it.updatedAt },
            remoteUpdatedAtOf = { it.updatedAtMs },
        )
        savedPlan.toDeleteLocalKeys.forEach { slug ->
            dao.deleteSavedAnime(slug)
        }
        savedPlan.toUpsertLocal.forEach { remote ->
            dao.upsertSavedAnime(remote.toRoomEntity())
        }
        val remoteSavedSlugs = remoteSaved.map { it.slug }.toSet()
        val savedBatchOps = mutableListOf<FirestoreBatchOp>()
        savedPlan.toDeleteRemoteKeys.forEach { slug ->
            savedBatchOps.add(FirestoreBatchOp.DeleteSaved(slug))
        }
        savedPlan.toUpsertRemote.forEach { local ->
            savedBatchOps.add(FirestoreBatchOp.UpsertSaved(local, knownExists = local.slug in remoteSavedSlugs))
        }
        savedPlan.staleTombstonesToDelete.forEach { slug ->
            val tKey = SyncTombstoneEntity.keyFor(SyncTombstoneEntity.TYPE_SAVED_ANIME, slug)
            dao.deleteSyncTombstone(tKey)
            if (tKey in remoteTombstoneMap) {
                savedBatchOps.add(FirestoreBatchOp.DeleteTombstone(SyncTombstoneEntity.TYPE_SAVED_ANIME, slug))
            }
        }
        if (savedBatchOps.isNotEmpty()) {
            firestoreRepo.commitBatchOperations(savedBatchOps).getOrThrow()
            telemetry.recordCommittedBatch(savedBatchOps.size)
        }
        knownRemoteSavedSlugs = (remoteSavedSlugs - savedPlan.toDeleteRemoteKeys.toSet()) +
            savedPlan.toUpsertRemote.map { it.slug }

        // 3. Watch history (tombstone-aware merge + monotonic completed flag)
        val remoteHistory = firestoreRepo.getWatchHistoryList(uid).getOrThrow()
        val localHistory = dao.observeHistory().first()
        val localHistoryByKey = localHistory.associateBy { it.key }
        val remoteHistoryByKey = remoteHistory.associateBy { it.entryKey }
        val historyPlan = planTombstoneAwareMerge(
            localItems = localHistory,
            remoteItems = remoteHistory,
            tombstones = historyTombstones,
            pushLocalData = pushLocalData,
            localKeyOf = { it.key },
            remoteKeyOf = { it.entryKey },
            localUpdatedAtOf = { it.watchedAt },
            remoteUpdatedAtOf = { it.watchedAtMs },
        )
        historyPlan.toDeleteLocalKeys.forEach { key ->
            dao.deleteHistoryEntry(key)
        }
        historyPlan.toUpsertLocal.forEach { remote ->
            val local = localHistoryByKey[remote.entryKey]
            val merged = remote.toRoomEntity().let { entity ->
                if (local?.completed == true && !entity.completed) entity.copy(completed = true) else entity
            }
            dao.upsertWatchHistory(merged)
        }
        val historyBatchOps = mutableListOf<FirestoreBatchOp>()
        historyPlan.toDeleteRemoteKeys.forEach { key ->
            historyBatchOps.add(FirestoreBatchOp.DeleteHistory(key))
        }
        historyPlan.toUpsertRemote.forEach { local ->
            val remote = remoteHistoryByKey[local.key]
            val merged = if (remote?.completed == true && !local.completed) {
                local.copy(completed = true)
            } else {
                local
            }
            historyBatchOps.add(FirestoreBatchOp.UpsertHistory(merged, knownExists = remote != null))
        }
        historyPlan.staleTombstonesToDelete.forEach { key ->
            val tKey = SyncTombstoneEntity.keyFor(SyncTombstoneEntity.TYPE_WATCH_HISTORY, key)
            dao.deleteSyncTombstone(tKey)
            if (tKey in remoteTombstoneMap) {
                historyBatchOps.add(FirestoreBatchOp.DeleteTombstone(SyncTombstoneEntity.TYPE_WATCH_HISTORY, key))
            }
        }
        if (historyBatchOps.isNotEmpty()) {
            firestoreRepo.commitBatchOperations(historyBatchOps).getOrThrow()
            telemetry.recordCommittedBatch(historyBatchOps.size)
        }
        knownRemoteHistoryKeys = (remoteHistoryByKey.keys - historyPlan.toDeleteRemoteKeys.toSet()) +
            historyPlan.toUpsertRemote.map { it.key }

        // 4. Playback sessions
        val remoteSessions = firestoreRepo.getPlaybackSessionsList(uid).getOrThrow()
        val localSessions = dao.observePlaybackSessions().first()
        val localBySignature = localSessions.associateBy {
            PlaybackSessionDoc.deterministicSessionKey(it.slug, it.episodeNumber, it.startedAtMs)
        }
        val remoteBySignature = remoteSessions.associateBy {
            PlaybackSessionDoc.deterministicSessionKey(it.slug, it.episodeNumber.toInt(), it.startedAtMs)
        }

        remoteSessions.forEach { remote ->
            val key = PlaybackSessionDoc.deterministicSessionKey(
                remote.slug,
                remote.episodeNumber.toInt(),
                remote.startedAtMs,
            )
            val local = localBySignature[key]
            if (local == null) {
                dao.insertPlaybackSession(remote.toRoomEntity())
            } else if (remote.watchedDurationMs > local.watchedDurationMs) {
                dao.updatePlaybackSession(
                    id = local.id,
                    endedAtMs = remote.endedAtMs,
                    watchedDurationMs = remote.watchedDurationMs,
                    playbackSpeed = remote.playbackSpeed.toFloat(),
                )
            }
        }
        val pushedSessionKeys = mutableSetOf<String>()
        if (pushLocalData) {
            val sessionOps = mutableListOf<FirestoreBatchOp>()
            localSessions.forEach { local ->
                val key = PlaybackSessionDoc.deterministicSessionKey(
                    local.slug,
                    local.episodeNumber,
                    local.startedAtMs,
                )
                val remote = remoteBySignature[key]
                if (remote == null || local.watchedDurationMs > remote.watchedDurationMs) {
                    sessionOps.add(FirestoreBatchOp.UpsertSession(local, knownExists = remote != null))
                    pushedSessionKeys += key
                }
            }
            if (sessionOps.isNotEmpty()) {
                firestoreRepo.commitBatchOperations(sessionOps).getOrThrow()
                telemetry.recordCommittedBatch(sessionOps.size)
            }
        }
        knownRemoteSessionKeys = remoteBySignature.keys + pushedSessionKeys

        // 5. Public community profile, wallet, point claims & public library mirror
        syncPublicProfileAndLibraryInternal(
            user = user,
            isGuestOnboardingNewAccount = isGuestOnboardingNewAccount,
            prefetchedPublicProfile = prefetchedPublicProfile,
        )
    }

    private suspend fun syncPublicProfileAndLibraryInternal(
        user: FirebaseUser,
        isGuestOnboardingNewAccount: Boolean,
        prefetchedPublicProfile: PublicUserProfile? = null,
    ) {
        val repo = communityRepo ?: return
        val uid = user.uid
        try {
            val saved = dao.observeSavedAnime().first()
            val historySnapshot = dao.observeHistory().first()
            val historyCount = historySnapshot.size
            val watchingCount = saved.count { it.watchStatus == WatchStatus.WATCHING.name }
            val completedCount = saved.count { it.watchStatus == WatchStatus.COMPLETED.name }
            val playbackSnapshot = dao.observePlaybackSessions().first()
            val latestWatch = historySnapshot.maxByOrNull { it.watchedAt }
            val totalWatchMinutes = (playbackSnapshot.sumOf {
                it.watchedDurationMs.coerceAtLeast(0L)
            } / 60_000L).toInt().coerceAtLeast(0)

            val guestOnboarding = if (isGuestOnboardingNewAccount) {
                preferences.consumeGuestOnboardingState()
            } else {
                null
            }

            // Merge PointClaimsState strictly inside this UID's scope using offline per-key deltas
            val remoteClaimsResult = repo.getPointClaimsOnce(uid)
            val remoteClaims = if (remoteClaimsResult.isSuccess) {
                remoteClaimsResult.getOrNull()
            } else {
                Log.w("FirestoreSync", "getPointClaimsOnce failed for $uid: ${remoteClaimsResult.exceptionOrNull()?.message}")
                null
            }
            val localClaims = preferences.pointClaimsFlowFor(uid).first()
            val pendingDeltas = preferences.getPendingPointDeltasFor(uid)
            val guestClaims = guestOnboarding?.third
            val mergeResult = mergePointClaimsWithDeltas(
                remoteClaims = remoteClaims,
                localClaims = localClaims,
                guestClaims = guestClaims,
                localPendingDeltas = pendingDeltas,
            )
            val mergedClaims = mergeResult.mergedState
            preferences.savePointClaimsFor(uid, mergedClaims)
            val hasClaimData = mergedClaims.lifetimeEarnedPoints > 0 ||
                mergedClaims.claimedEpisodeKeys.isNotEmpty() ||
                mergedClaims.claimedCompletedSlugs.isNotEmpty() ||
                mergedClaims.claimedSavedSlugs.isNotEmpty()
            if (remoteClaimsResult.isSuccess) {
                val pushSucceeded = if (hasClaimData && mergedClaims != remoteClaims) {
                    repo.savePointClaims(uid, mergedClaims).isSuccess
                } else {
                    true
                }
                if (pushSucceeded && mergeResult.acknowledgedDeltaIds.isNotEmpty()) {
                    preferences.clearAcknowledgedPendingPointDeltasFor(uid, mergeResult.acknowledgedDeltaIds)
                }
            }

            // Hydrate StoreWallet strictly for this UID (never copy another account's wallet)
            val remoteWallet = (repo.observeStoreWallet(uid).first() as? CommunityLoadState.Success)?.data
            val guestWallet = guestOnboarding?.second
            if (remoteWallet != null) {
                preferences.saveLocalStoreWalletFor(uid, remoteWallet)
            } else if (isGuestOnboardingNewAccount && guestWallet != null &&
                (guestWallet.ownedItemIds.isNotEmpty() || guestWallet.spentPoints > 0)
            ) {
                val migrated = guestWallet.copy(updatedAtMs = System.currentTimeMillis())
                preferences.saveLocalStoreWalletFor(uid, migrated)
                repo.saveStoreWallet(migrated)
            }

            // Authoritative public profile hydration — reuse pre-fetched probe when available to save a read
            var existingRemote = if (prefetchedPublicProfile != null) {
                prefetchedPublicProfile
            } else {
                val existingRemoteResult = repo.getOwnPublicProfileOnce()
                if (existingRemoteResult.isFailure) {
                    val err = existingRemoteResult.exceptionOrNull()
                    provisionFailure(
                        uid = uid,
                        stage = ProfileProvisionStage.PUBLIC_PROFILE,
                        operation = "get_own_public_profile",
                        error = err ?: IllegalStateException("Public profile read failed"),
                    )
                    _syncState.value = CloudSyncState.Error(
                        err?.localizedMessage ?: "No se pudo verificar tu perfil en la nube.",
                    )
                    return
                }
                existingRemoteResult.getOrNull()
            }
            if (existingRemote?.publicVisible == false) {
                val restoreResult = repo.restorePublicVisibilityIfAllowed(uid)
                if (restoreResult.isSuccess && restoreResult.getOrNull() == true) {
                    existingRemote = existingRemote.copy(publicVisible = true)
                } else if (restoreResult.isFailure) {
                    provisionFailure(
                        uid = uid,
                        stage = ProfileProvisionStage.PUBLIC_PROFILE,
                        operation = "restore_expired_public_visibility",
                        error = restoreResult.exceptionOrNull()
                            ?: IllegalStateException("Public profile visibility restoration failed"),
                    )
                }
            }
            val genresMap = preferences.savedGenresMapFlow.first()
            val computedGenreStats = com.example.domain.model.GenreAffinityCalculator.computeAffinity(
                saved = saved,
                history = historySnapshot,
                genresMap = genresMap,
                pinnedSlugs = existingRemote?.pinnedFavorites?.map { it.slug }?.toSet().orEmpty(),
            )
            val savedProfile = if (existingRemote != null) {
                val now = System.currentTimeMillis()
                val genrePayload = computedGenreStats.ifEmpty {
                    com.example.domain.model.GenreAffinityCalculator.sanitizeGenreStats(existingRemote.genreStats)
                }
                val candidateSnapshot = PublicProfileCountsSnapshot(
                    savedCount = saved.size,
                    watchingCount = watchingCount,
                    completedCount = completedCount,
                    watchedEpisodesCount = historyCount,
                    recentActivityTitle = latestWatch?.animeTitle ?: existingRemote.recentActivityTitle,
                    recentActivityDetail = latestWatch?.let { "Visto episodio ${it.episodeNumber}" } ?: existingRemote.recentActivityDetail,
                    totalWatchMinutes = totalWatchMinutes,
                    genreStats = genrePayload,
                )
                val previousSnapshot = PublicProfileCountsSnapshot.fromProfile(existingRemote)
                var countsUpdated = false
                if (candidateSnapshot.hasMeaningfulDifference(previousSnapshot)) {
                    // Only update counters and derived genre affinity when something truly changed
                    val countsUpdate = mutableMapOf<String, Any>(
                        "savedCount" to saved.size.toLong(),
                        "watchingCount" to watchingCount.toLong(),
                        "completedCount" to completedCount.toLong(),
                        "watchedEpisodesCount" to historyCount.toLong(),
                        "recentActivityTitle" to candidateSnapshot.recentActivityTitle,
                        "recentActivityDetail" to candidateSnapshot.recentActivityDetail,
                        "totalWatchMinutes" to totalWatchMinutes.toLong(),
                        "updatedAtMs" to now,
                    )
                    if (com.example.domain.model.GenreAffinityCalculator.hasMeaningfulDifference(existingRemote.genreStats, genrePayload)) {
                        countsUpdate["genreStats"] = genrePayload.take(6).map { entry ->
                            mapOf(
                                "genre" to entry.genre.take(32),
                                "count" to entry.count.coerceAtLeast(0),
                                "percentage" to entry.percentage.coerceIn(0, 100),
                            )
                        }
                    }
                    val patchRes = repo.updatePublicProfileFields(uid, countsUpdate)
                    if (patchRes.isSuccess) {
                        countsUpdated = true
                        lastUploadedProfileSnapshot = candidateSnapshot
                    } else {
                        provisionFailure(
                            uid = uid,
                            stage = ProfileProvisionStage.PUBLIC_PROFILE,
                            operation = "update_public_profile_counts",
                            error = patchRes.exceptionOrNull() ?: IllegalStateException("Counts update failed"),
                        )
                    }
                } else {
                    lastUploadedProfileSnapshot = previousSnapshot
                    telemetry.recordSkippedProfileUpdate()
                }
                val provisionRes = repo.ensurePublicProfileProvisioned(existingRemote)
                if (provisionRes.isSuccess) {
                    ProfileProvisionLogger.success(
                        uid = uid,
                        stage = ProfileProvisionStage.USERNAME_RESERVATION,
                        operation = "ensure_public_profile_and_handle",
                        attempt = provisionAttempts[uid] ?: 1,
                    )
                } else {
                    provisionFailure(
                        uid = uid,
                        stage = ProfileProvisionStage.USERNAME_RESERVATION,
                        operation = "ensure_public_profile_and_handle",
                        error = provisionRes.exceptionOrNull()
                            ?: IllegalStateException("Public profile provisioning failed"),
                    )
                    throw provisionRes.exceptionOrNull()
                        ?: IllegalStateException("No se pudo completar la reserva del perfil público.")
                }
                val hydrated = existingRemote.copy(
                    userId = uid,
                    genreStats = genrePayload,
                    savedCount = saved.size,
                    watchingCount = watchingCount,
                    completedCount = completedCount,
                    watchedEpisodesCount = historyCount,
                    recentActivityTitle = latestWatch?.animeTitle ?: existingRemote.recentActivityTitle,
                    recentActivityDetail = latestWatch?.let { "Visto episodio ${it.episodeNumber}" }
                        ?: existingRemote.recentActivityDetail,
                    totalWatchMinutes = totalWatchMinutes,
                    updatedAtMs = if (countsUpdated) now else existingRemote.updatedAtMs,
                )
                cachedOwnPublicProfile = hydrated
                // Keep local copy synchronized with server-authoritative profile (including adminIdentity)
                val localProfile = preferences.localProfileFlowFor(uid).first()
                val authoritative = if (existingRemote.updatedAtMs >= localProfile.updatedAtMs) {
                    hydrated
                } else {
                    localProfile.copy(
                        adminIdentity = if (existingRemote.adminIdentity.enabled || existingRemote.adminIdentity.isAdminIdentity) {
                            existingRemote.adminIdentity
                        } else {
                            localProfile.adminIdentity
                        },
                        savedCount = saved.size,
                        watchingCount = watchingCount,
                        completedCount = completedCount,
                        watchedEpisodesCount = historyCount,
                    )
                }
                preferences.saveLocalProfileFor(uid, authoritative)
                authoritative
            } else {
                val seedDraft = if (isGuestOnboardingNewAccount) {
                    guestOnboarding?.first ?: PublicUserProfile(userId = uid)
                } else {
                    preferences.localProfileFlowFor(uid).first()
                }
                val googlePhoto = user.photoUrl?.toString()?.takeIf { it.startsWith("https://") }
                val baseNew = seedDraft.copy(
                    userId = uid,
                    username = seedDraft.username.takeIf { it != "Explorador" && it.isNotBlank() }
                        ?: user.displayName?.takeIf { it.isNotBlank() }?.take(40)
                        ?: "Explorador",
                    avatarType = if (seedDraft.avatarValue != ProfileArtworkCatalog.DEFAULT_AVATAR_ID) {
                        seedDraft.avatarType
                    } else if (googlePhoto != null) {
                        MediaSourceType.HTTPS_URL
                    } else {
                        MediaSourceType.PRESET
                    },
                    avatarValue = if (seedDraft.avatarValue != ProfileArtworkCatalog.DEFAULT_AVATAR_ID) {
                        seedDraft.avatarValue
                    } else {
                        googlePhoto ?: ProfileArtworkCatalog.DEFAULT_AVATAR_ID
                    },
                    savedCount = saved.size,
                    watchingCount = watchingCount,
                    completedCount = completedCount,
                    watchedEpisodesCount = historyCount,
                    updatedAtMs = System.currentTimeMillis(),
                )

                val requestedHandle = HandleValidator.normalize(
                    seedDraft.handleLower.ifBlank { seedDraft.handle },
                )
                if (isGuestOnboardingNewAccount && requestedHandle.isNotBlank() &&
                    HandleValidator.validateFormat(requestedHandle) == null
                ) {
                    val claimResult = repo.ensurePublicProfileProvisioned(
                        profile = baseNew.copy(handle = requestedHandle, handleLower = requestedHandle),
                    )
                    if (claimResult.isSuccess) {
                        val claimed = claimResult.getOrThrow()
                        preferences.saveLocalProfileFor(uid, claimed)
                        ProfileProvisionLogger.success(
                            uid = uid,
                            stage = ProfileProvisionStage.USERNAME_RESERVATION,
                            operation = "ensure_public_profile_and_handle",
                            attempt = provisionAttempts[uid] ?: 1,
                        )
                        claimed
                    } else if (claimResult.exceptionOrNull() is HandleAlreadyTakenException) {
                        val suggestions = repo.suggestAvailableHandles(requestedHandle, uid)
                            .getOrDefault(HandleValidator.buildCandidates(requestedHandle, uid))
                        // Provision a temporary unique handle immediately while letting the user pick their preferred handle
                        val fallbackResult = repo.ensurePublicProfileProvisioned(
                            baseNew.copy(handle = "", handleLower = ""),
                        )
                        if (fallbackResult.isFailure) {
                            provisionFailure(
                                uid = uid,
                                stage = ProfileProvisionStage.USERNAME_RESERVATION,
                                operation = "ensure_fallback_profile_and_handle",
                                error = fallbackResult.exceptionOrNull()
                                    ?: IllegalStateException("Fallback public profile provisioning failed"),
                            )
                            throw fallbackResult.exceptionOrNull()
                                ?: IllegalStateException("Fallback public profile provisioning failed")
                        }
                        val fallbackSaved = fallbackResult.getOrNull() ?: baseNew
                        preferences.saveLocalProfileFor(uid, fallbackSaved)
                        _pendingHandleCollision.value = PendingHandleCollision(
                            uid = uid,
                            attemptedHandle = requestedHandle,
                            draftProfile = fallbackSaved,
                            suggestions = suggestions,
                        )
                        fallbackSaved
                    } else {
                        val autoResult = repo.ensurePublicProfileProvisioned(
                            baseNew.copy(handle = "", handleLower = ""),
                        )
                        if (autoResult.isFailure) {
                            provisionFailure(
                                uid = uid,
                                stage = ProfileProvisionStage.PUBLIC_PROFILE,
                                operation = "ensure_public_profile",
                                error = autoResult.exceptionOrNull()
                                    ?: IllegalStateException("Public profile provisioning failed"),
                            )
                            throw autoResult.exceptionOrNull()
                                ?: IllegalStateException("Public profile provisioning failed")
                        }
                        val autoSaved = autoResult.getOrNull() ?: baseNew
                        preferences.saveLocalProfileFor(uid, autoSaved)
                        autoSaved
                    }
                } else {
                    val provisionResult = repo.ensurePublicProfileProvisioned(baseNew)
                    if (provisionResult.isSuccess) {
                        val provisioned = provisionResult.getOrThrow()
                        preferences.saveLocalProfileFor(uid, provisioned)
                        ProfileProvisionLogger.success(
                            uid = uid,
                            stage = ProfileProvisionStage.PUBLIC_PROFILE,
                            operation = "ensure_public_profile",
                            attempt = provisionAttempts[uid] ?: 1,
                        )
                        ProfileProvisionLogger.success(
                            uid = uid,
                            stage = ProfileProvisionStage.USERNAME_RESERVATION,
                            operation = "ensure_username_reservation",
                            attempt = provisionAttempts[uid] ?: 1,
                        )
                        provisioned
                    } else {
                        provisionFailure(
                            uid = uid,
                            stage = ProfileProvisionStage.PUBLIC_PROFILE,
                            operation = "ensure_public_profile",
                            error = provisionResult.exceptionOrNull()
                                ?: IllegalStateException("Public profile provisioning failed"),
                        )
                        throw provisionResult.exceptionOrNull()
                            ?: IllegalStateException("No se pudo completar el perfil público.")
                    }
                }
            }

            repo.syncFullPublicLibrary(
                savedAnime = saved,
                showPublicLibrary = savedProfile.showPublicLibrary,
                visibleStatuses = savedProfile.visibleStatuses,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            provisionFailure(
                uid = uid,
                stage = ProfileProvisionStage.PUBLIC_PROFILE,
                operation = "profile_library_sync",
                error = e,
            )
            throw e
        }
    }

    private fun mergePointClaims(
        remoteClaims: PointClaimsState?,
        localClaims: PointClaimsState,
        guestClaims: PointClaimsState?,
        localPendingDeltas: List<PendingPointClaimDelta> = emptyList(),
    ): PointClaimsState = mergePointClaimsWithDeltas(
        remoteClaims = remoteClaims,
        localClaims = localClaims,
        guestClaims = guestClaims,
        localPendingDeltas = localPendingDeltas,
    ).mergedState

    private fun attachRealtimeListenersLocked(uid: String) {
        val profileJob = scope.launch {
            firestoreRepo.observeUserProfile(uid)
                .catch { error ->
                    unwrapFirestoreStreamError(error, "profile")
                }
                .collect { remoteProfile ->
                    if (remoteProfile != null) {
                        val localUpdated = preferences.getSettingsUpdatedAtMs()
                        if (remoteProfile.updatedAtMs > localUpdated) {
                            val current = preferences.settingsFlow.first()
                            preferences.applyRemoteSettings(
                                remote = remoteProfile.applyToSettings(current),
                                remoteUpdatedAtMs = remoteProfile.updatedAtMs,
                            )
                        }
                    }
                }
        }

        val savedJob = scope.launch {
            firestoreRepo.observeSavedAnimeChanges(uid)
                .catch { error ->
                    unwrapFirestoreStreamError(error, "saved_anime")
                }
                .collect { delta ->
                    if (delta.isInitialSnapshot) {
                        val currentSlugs = delta.upserts.map { it.slug }.toSet()
                        val deletedSlugs = knownRemoteSavedSlugs - currentSlugs
                        deletedSlugs.forEach { slug ->
                            dao.deleteSavedAnime(slug)
                        }
                        knownRemoteSavedSlugs = currentSlugs
                    } else if (delta.removedKeys.isNotEmpty()) {
                        delta.removedKeys.forEach { slug ->
                            dao.deleteSavedAnime(slug)
                        }
                        knownRemoteSavedSlugs = knownRemoteSavedSlugs - delta.removedKeys.toSet()
                    }
                    if (!delta.isInitialSnapshot && delta.upserts.isNotEmpty()) {
                        knownRemoteSavedSlugs = knownRemoteSavedSlugs + delta.upserts.map { it.slug }
                    }

                    delta.upserts.forEach { remote ->
                        val tombstone = dao.getSyncTombstone(
                            SyncTombstoneEntity.keyFor(SyncTombstoneEntity.TYPE_SAVED_ANIME, remote.slug),
                        )
                        if (tombstone != null && tombstone.deletedAtMs >= remote.updatedAtMs) {
                            dao.deleteSavedAnime(remote.slug)
                            return@forEach
                        }
                        val local = dao.getSavedEntry(remote.slug)
                        if (local == null || remote.updatedAtMs > local.updatedAt) {
                            dao.upsertSavedAnime(remote.toRoomEntity())
                        }
                    }
                    _syncState.value = CloudSyncState.Synced(
                        lastSyncedAtMs = System.currentTimeMillis(),
                        syncedItemsCount = delta.totalSize,
                    )
                }
        }

        val historyJob = scope.launch {
            firestoreRepo.observeWatchHistoryChanges(uid)
                .catch { error ->
                    unwrapFirestoreStreamError(error, "watch_history")
                }
                .collect { delta ->
                    if (delta.isInitialSnapshot) {
                        val currentKeys = delta.upserts.map { it.entryKey }.toSet()
                        val deletedKeys = knownRemoteHistoryKeys - currentKeys
                        deletedKeys.forEach { key ->
                            dao.deleteHistoryEntry(key)
                        }
                        knownRemoteHistoryKeys = currentKeys
                    } else if (delta.removedKeys.isNotEmpty()) {
                        delta.removedKeys.forEach { key ->
                            dao.deleteHistoryEntry(key)
                        }
                        knownRemoteHistoryKeys = knownRemoteHistoryKeys - delta.removedKeys.toSet()
                    }
                    if (!delta.isInitialSnapshot && delta.upserts.isNotEmpty()) {
                        knownRemoteHistoryKeys = knownRemoteHistoryKeys + delta.upserts.map { it.entryKey }
                    }

                    delta.upserts.forEach { remote ->
                        val tombstone = dao.getSyncTombstone(
                            SyncTombstoneEntity.keyFor(SyncTombstoneEntity.TYPE_WATCH_HISTORY, remote.entryKey),
                        )
                        if (tombstone != null && tombstone.deletedAtMs >= remote.watchedAtMs) {
                            dao.deleteHistoryEntry(remote.entryKey)
                            return@forEach
                        }
                        val local = dao.getHistoryEntry(remote.entryKey)
                        if (local == null || remote.watchedAtMs > local.watchedAt) {
                            val merged = remote.toRoomEntity().let { entity ->
                                if (local?.completed == true && !entity.completed) entity.copy(completed = true) else entity
                            }
                            dao.upsertWatchHistory(merged)
                        }
                    }
                }
        }

        val tombstonesJob = scope.launch {
            firestoreRepo.observeSyncTombstoneChanges(uid)
                .catch { error ->
                    unwrapFirestoreStreamError(error, "sync_tombstones")
                }
                .collect { delta ->
                    delta.upserts.forEach { doc ->
                        val remoteEntity = doc.toRoomEntity()
                        knownRemoteTombstoneKeys = knownRemoteTombstoneKeys + remoteEntity.tombstoneKey
                        val localTombstone = dao.getSyncTombstone(remoteEntity.tombstoneKey)
                        if (localTombstone == null || remoteEntity.deletedAtMs > localTombstone.deletedAtMs) {
                            dao.upsertSyncTombstone(remoteEntity)
                        }
                        when (remoteEntity.entityType) {
                            SyncTombstoneEntity.TYPE_SAVED_ANIME -> {
                                val localItem = dao.getSavedEntry(remoteEntity.entityKey)
                                if (localItem != null && remoteEntity.deletedAtMs >= localItem.updatedAt) {
                                    dao.deleteSavedAnime(remoteEntity.entityKey)
                                }
                            }
                            SyncTombstoneEntity.TYPE_WATCH_HISTORY -> {
                                val localItem = dao.getHistoryEntry(remoteEntity.entityKey)
                                if (localItem != null && remoteEntity.deletedAtMs >= localItem.watchedAt) {
                                    dao.deleteHistoryEntry(remoteEntity.entityKey)
                                }
                            }
                        }
                    }
                    if (delta.removedKeys.isNotEmpty()) {
                        knownRemoteTombstoneKeys = knownRemoteTombstoneKeys - delta.removedKeys.toSet()
                    }
                }
        }

        val sessionsJob = scope.launch {
            firestoreRepo.observePlaybackSessionChanges(uid)
                .catch { error ->
                    unwrapFirestoreStreamError(error, "playback_sessions")
                }
                .collect { delta ->
                    if (delta.upserts.isEmpty()) return@collect
                    val localByKey = dao.observePlaybackSessions().first().associateBy {
                        PlaybackSessionDoc.deterministicSessionKey(it.slug, it.episodeNumber, it.startedAtMs)
                    }
                    delta.upserts.forEach { remote ->
                        val key = PlaybackSessionDoc.deterministicSessionKey(
                            remote.slug,
                            remote.episodeNumber.toInt(),
                            remote.startedAtMs,
                        )
                        val local = localByKey[key]
                        if (local == null) {
                            dao.insertPlaybackSession(remote.toRoomEntity())
                        } else if (remote.watchedDurationMs > local.watchedDurationMs) {
                            dao.updatePlaybackSession(
                                id = local.id,
                                endedAtMs = remote.endedAtMs,
                                watchedDurationMs = remote.watchedDurationMs,
                                playbackSpeed = remote.playbackSpeed.toFloat(),
                            )
                        }
                    }
                }
        }

        val claimsJob = communityRepo?.let { repo ->
            scope.launch {
                repo.observePointClaims(uid)
                    .catch { error ->
                        unwrapFirestoreStreamError(error, "point_claims")
                    }
                    .collect { state ->
                        val remoteClaims = (state as? CommunityLoadState.Success)?.data ?: return@collect
                        val pendingDeltas = preferences.getPendingPointDeltasFor(uid)
                        preferences.updatePointClaimsFor(uid) { localClaims ->
                            mergePointClaims(
                                remoteClaims = remoteClaims,
                                localClaims = localClaims,
                                guestClaims = null,
                                localPendingDeltas = pendingDeltas,
                            )
                        }
                    }
            }
        }

        listenerJobs = listOfNotNull(profileJob, savedJob, historyJob, tombstonesJob, sessionsJob, claimsJob)
    }

    private fun unwrapFirestoreStreamError(error: Throwable, streamName: String) {
        val firestoreError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        if (firestoreError == null && error is CancellationException) throw error
        val rootError = firestoreError ?: error
        _syncState.value = CloudSyncState.Error(
            rootError.localizedMessage ?: "Error en sincronización ($streamName)",
        )
    }

    private suspend fun flushPendingSyncInternal(
        uid: String,
        reason: String,
    ): Result<Int> {
        if (auth.currentUser?.uid != uid) return Result.success(0)
        if (preferences.isAccountDeletionPending(uid)) return Result.success(0)
        return flushMutex.withLock {
            if (auth.currentUser?.uid != uid) return@withLock Result.success(0)
            if (preferences.isAccountDeletionPending(uid)) return@withLock Result.success(0)

            val snapshot = queueMutex.withLock {
                ensureQueueLoadedLocked(uid)
                pendingQueue
            }
            if (snapshot.isEmpty) {
                return@withLock Result.success(0)
            }

            Log.d("FirestoreSync", "Flushing ${snapshot.totalPendingCount} dirty keys (reason=$reason)")
            try {
                var totalCommittedOps = 0

                if (snapshot.clearSavedAnimePending) {
                    firestoreRepo.clearSavedAnime().getOrThrow()
                    knownRemoteSavedSlugs = emptySet()
                }
                if (snapshot.clearHistoryPending) {
                    firestoreRepo.clearWatchHistoryAndSessions().getOrThrow()
                    knownRemoteHistoryKeys = emptySet()
                    knownRemoteSessionKeys = emptySet()
                }

                val savedLocalBySlug = if (snapshot.savedUpserts.isNotEmpty() || snapshot.publicLibraryUpserts.isNotEmpty() || snapshot.publicProfileCountsDirty) {
                    dao.observeSavedAnime().first().associateBy { it.slug }
                } else {
                    emptyMap()
                }
                val historyLocalByKey = if (snapshot.historyUpserts.isNotEmpty() || snapshot.publicProfileCountsDirty) {
                    dao.observeHistory().first().associateBy { it.key }
                } else {
                    emptyMap()
                }
                val sessionsLocalByKey = if (snapshot.sessionKeys.isNotEmpty() || snapshot.publicProfileCountsDirty) {
                    dao.observePlaybackSessions().first().associateBy {
                        PlaybackSessionDoc.deterministicSessionKey(it.slug, it.episodeNumber, it.startedAtMs)
                    }
                } else {
                    emptyMap()
                }

                val batchOps = mutableListOf<FirestoreBatchOp>()
                val upsertedSavedSlugs = mutableSetOf<String>()
                val deletedSavedSlugs = mutableSetOf<String>()
                val upsertedHistoryKeys = mutableSetOf<String>()
                val deletedHistoryKeys = mutableSetOf<String>()
                val upsertedSessionKeys = mutableSetOf<String>()
                val upsertedTombstoneKeys = mutableSetOf<String>()
                val deletedTombstoneKeys = mutableSetOf<String>()

                snapshot.savedDeletes.forEach { (slug, deletedAtMs) ->
                    val tombstoneKey = SyncTombstoneEntity.keyFor(SyncTombstoneEntity.TYPE_SAVED_ANIME, slug)
                    val tombstone = SyncTombstoneEntity(
                        tombstoneKey = tombstoneKey,
                        entityType = SyncTombstoneEntity.TYPE_SAVED_ANIME,
                        entityKey = slug,
                        deletedAtMs = deletedAtMs,
                    )
                    batchOps.add(FirestoreBatchOp.UpsertTombstone(tombstone, knownExists = tombstoneKey in knownRemoteTombstoneKeys))
                    batchOps.add(FirestoreBatchOp.DeleteSaved(slug))
                    upsertedTombstoneKeys += tombstoneKey
                    deletedSavedSlugs += slug
                }

                snapshot.savedUpserts.forEach { slug ->
                    val entity = savedLocalBySlug[slug] ?: return@forEach
                    batchOps.add(FirestoreBatchOp.UpsertSaved(entity, knownExists = slug in knownRemoteSavedSlugs))
                    upsertedSavedSlugs += slug
                }

                snapshot.historyDeletes.forEach { (entryKey, deletedAtMs) ->
                    val tombstoneKey = SyncTombstoneEntity.keyFor(SyncTombstoneEntity.TYPE_WATCH_HISTORY, entryKey)
                    val tombstone = SyncTombstoneEntity(
                        tombstoneKey = tombstoneKey,
                        entityType = SyncTombstoneEntity.TYPE_WATCH_HISTORY,
                        entityKey = entryKey,
                        deletedAtMs = deletedAtMs,
                    )
                    batchOps.add(FirestoreBatchOp.UpsertTombstone(tombstone, knownExists = tombstoneKey in knownRemoteTombstoneKeys))
                    batchOps.add(FirestoreBatchOp.DeleteHistory(entryKey))
                    upsertedTombstoneKeys += tombstoneKey
                    deletedHistoryKeys += entryKey
                }

                snapshot.historyUpserts.forEach { entryKey ->
                    val entity = historyLocalByKey[entryKey] ?: return@forEach
                    batchOps.add(FirestoreBatchOp.UpsertHistory(entity, knownExists = entryKey in knownRemoteHistoryKeys))
                    upsertedHistoryKeys += entryKey
                }

                snapshot.sessionKeys.forEach { sessionKey ->
                    val entity = sessionsLocalByKey[sessionKey] ?: return@forEach
                    if (entity.watchedDurationMs > 0L) {
                        batchOps.add(FirestoreBatchOp.UpsertSession(entity, knownExists = sessionKey in knownRemoteSessionKeys))
                        upsertedSessionKeys += sessionKey
                    }
                }

                snapshot.tombstoneDeletes.forEach { tombstoneKey ->
                    val parts = tombstoneKey.split("::", limit = 2)
                    if (parts.size == 2) {
                        batchOps.add(FirestoreBatchOp.DeleteTombstone(parts[0], parts[1]))
                        deletedTombstoneKeys += tombstoneKey
                    }
                }

                val profileForPublic = if (communityRepo != null &&
                    (snapshot.publicLibraryUpserts.isNotEmpty() || snapshot.publicLibraryDeletes.isNotEmpty() || snapshot.publicProfileCountsDirty)
                ) {
                    cachedOwnPublicProfile ?: communityRepo.getOwnPublicProfileOnce().getOrNull()?.also {
                        cachedOwnPublicProfile = it
                    }
                } else {
                    null
                }

                if (profileForPublic != null) {
                    snapshot.publicLibraryDeletes.forEach { slug ->
                        batchOps.add(FirestoreBatchOp.DeletePublicLibrary(slug))
                    }
                    snapshot.publicLibraryUpserts.forEach { slug ->
                        val entity = savedLocalBySlug[slug] ?: return@forEach
                        val isVisible = profileForPublic.showPublicLibrary &&
                            profileForPublic.visibleStatuses.any { it.name == entity.watchStatus }
                        if (isVisible) {
                            batchOps.add(FirestoreBatchOp.UpsertPublicLibrary(entity, knownExists = slug in knownRemoteSavedSlugs))
                        } else if (slug in knownRemoteSavedSlugs) {
                            batchOps.add(FirestoreBatchOp.DeletePublicLibrary(slug))
                        }
                    }
                }

                if (batchOps.isNotEmpty()) {
                    firestoreRepo.commitBatchOperations(batchOps).getOrThrow()
                    totalCommittedOps += batchOps.size
                    telemetry.recordCommittedBatch(batchOps.size)
                }

                knownRemoteSavedSlugs = (knownRemoteSavedSlugs - deletedSavedSlugs) + upsertedSavedSlugs
                knownRemoteHistoryKeys = (knownRemoteHistoryKeys - deletedHistoryKeys) + upsertedHistoryKeys
                knownRemoteSessionKeys = knownRemoteSessionKeys + upsertedSessionKeys
                knownRemoteTombstoneKeys = (knownRemoteTombstoneKeys - deletedTombstoneKeys) + upsertedTombstoneKeys

                if (snapshot.settingsDirty) {
                    val user = auth.currentUser
                    if (user != null) {
                        val settings = preferences.settingsFlow.first()
                        val updatedAt = preferences.getSettingsUpdatedAtMs().coerceAtLeast(System.currentTimeMillis())
                        firestoreRepo.upsertUserProfile(user, settings, updatedAt).getOrThrow()
                        totalCommittedOps += 1
                    }
                }

                if (snapshot.publicProfileCountsDirty && communityRepo != null && profileForPublic != null) {
                    val updated = syncPublicProfileCountsIfChanged(
                        uid = uid,
                        repo = communityRepo,
                        profile = profileForPublic,
                        saved = savedLocalBySlug.values.toList(),
                        history = historyLocalByKey.values.toList(),
                        sessions = sessionsLocalByKey.values.toList(),
                    )
                    if (updated) totalCommittedOps += 1
                }

                queueMutex.withLock {
                    // Remove only the keys that were included in this flushed snapshot (preserve concurrent edits).
                    val current = pendingQueue
                    val remaining = PendingSyncQueueSnapshot(
                        savedUpserts = current.savedUpserts - snapshot.savedUpserts,
                        savedDeletes = current.savedDeletes.filter { (k, v) -> snapshot.savedDeletes[k] != v },
                        historyUpserts = current.historyUpserts - snapshot.historyUpserts,
                        historyDeletes = current.historyDeletes.filter { (k, v) -> snapshot.historyDeletes[k] != v },
                        sessionKeys = current.sessionKeys - snapshot.sessionKeys,
                        tombstoneDeletes = current.tombstoneDeletes - snapshot.tombstoneDeletes,
                        publicLibraryUpserts = current.publicLibraryUpserts - snapshot.publicLibraryUpserts,
                        publicLibraryDeletes = current.publicLibraryDeletes - snapshot.publicLibraryDeletes,
                        publicProfileCountsDirty = current.publicProfileCountsDirty && current.lastEnqueuedAtMs > snapshot.lastEnqueuedAtMs,
                        settingsDirty = current.settingsDirty && current.lastEnqueuedAtMs > snapshot.lastEnqueuedAtMs,
                        clearSavedAnimePending = false,
                        clearHistoryPending = false,
                        lastEnqueuedAtMs = if (current.lastEnqueuedAtMs > snapshot.lastEnqueuedAtMs) current.lastEnqueuedAtMs else 0L,
                    )
                    pendingQueue = remaining
                    _pendingSyncCount.value = remaining.totalPendingCount
                    preferences.savePendingSyncQueueJson(uid, if (remaining.isEmpty) "" else remaining.encode())
                }

                val now = System.currentTimeMillis()
                _lastSyncedAtMs.value = now
                if (_syncState.value is CloudSyncState.Error || _syncState.value is CloudSyncState.Synced) {
                    _syncState.value = CloudSyncState.Synced(
                        lastSyncedAtMs = now,
                        syncedItemsCount = savedLocalBySlug.size,
                    )
                }
                Result.success(totalCommittedOps)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _syncState.value = CloudSyncState.Error(
                    e.localizedMessage ?: "Sincronización pendiente; se reintentará al recuperar conexión.",
                )
                Result.failure(e)
            }
        }
    }

    private suspend fun syncPublicProfileCountsIfChanged(
        uid: String,
        repo: CommunityProfileRepository,
        profile: PublicUserProfile,
        saved: List<SavedAnimeEntity>,
        history: List<WatchHistoryEntity>,
        sessions: List<PlaybackSessionEntity>,
    ): Boolean {
        val latestWatch = history.maxByOrNull { it.watchedAt }
        val totalWatchMinutes = (sessions.sumOf { it.watchedDurationMs.coerceAtLeast(0L) } / 60_000L)
            .toInt()
            .coerceAtLeast(0)
        val genresMap = preferences.savedGenresMapFlow.first()
        val computedGenres = com.example.domain.model.GenreAffinityCalculator.computeAffinity(
            saved = saved,
            history = history,
            genresMap = genresMap,
            pinnedSlugs = profile.pinnedFavorites.map { it.slug }.toSet(),
        )
        val genrePayload = computedGenres.ifEmpty {
            com.example.domain.model.GenreAffinityCalculator.sanitizeGenreStats(profile.genreStats)
        }
        val candidateSnapshot = PublicProfileCountsSnapshot(
            savedCount = saved.size,
            watchingCount = saved.count { it.watchStatus == WatchStatus.WATCHING.name },
            completedCount = saved.count { it.watchStatus == WatchStatus.COMPLETED.name },
            watchedEpisodesCount = history.size,
            recentActivityTitle = latestWatch?.animeTitle ?: profile.recentActivityTitle,
            recentActivityDetail = latestWatch?.let { "Visto episodio ${it.episodeNumber}" } ?: profile.recentActivityDetail,
            totalWatchMinutes = totalWatchMinutes,
            genreStats = genrePayload,
        )
        val previousSnapshot = lastUploadedProfileSnapshot ?: PublicProfileCountsSnapshot.fromProfile(profile)
        if (!candidateSnapshot.hasMeaningfulDifference(previousSnapshot)) {
            telemetry.recordSkippedProfileUpdate()
            return false
        }

        val fields = mutableMapOf<String, Any>(
            "savedCount" to candidateSnapshot.savedCount.toLong(),
            "watchingCount" to candidateSnapshot.watchingCount.toLong(),
            "completedCount" to candidateSnapshot.completedCount.toLong(),
            "watchedEpisodesCount" to candidateSnapshot.watchedEpisodesCount.toLong(),
            "recentActivityTitle" to candidateSnapshot.recentActivityTitle,
            "recentActivityDetail" to candidateSnapshot.recentActivityDetail,
            "totalWatchMinutes" to candidateSnapshot.totalWatchMinutes.toLong(),
            "updatedAtMs" to System.currentTimeMillis(),
        )
        if (com.example.domain.model.GenreAffinityCalculator.hasMeaningfulDifference(previousSnapshot.genreStats, genrePayload)) {
            fields["genreStats"] = genrePayload.take(6).map { entry ->
                mapOf(
                    "genre" to entry.genre.take(32),
                    "count" to entry.count.coerceAtLeast(0),
                    "percentage" to entry.percentage.coerceIn(0, 100),
                )
            }
        }
        val res = repo.updatePublicProfileFields(userId = uid, fields = fields)
        if (res.isSuccess) {
            lastUploadedProfileSnapshot = candidateSnapshot
            cachedOwnPublicProfile = profile.copy(
                savedCount = candidateSnapshot.savedCount,
                watchingCount = candidateSnapshot.watchingCount,
                completedCount = candidateSnapshot.completedCount,
                watchedEpisodesCount = candidateSnapshot.watchedEpisodesCount,
                recentActivityTitle = candidateSnapshot.recentActivityTitle,
                recentActivityDetail = candidateSnapshot.recentActivityDetail,
                totalWatchMinutes = candidateSnapshot.totalWatchMinutes,
                genreStats = genrePayload,
            )
            return true
        } else {
            provisionFailure(
                uid = uid,
                stage = ProfileProvisionStage.PUBLIC_PROFILE,
                operation = "update_profile_counts_after_activity",
                error = res.exceptionOrNull() ?: IllegalStateException("Profile counts update failed"),
            )
            throw res.exceptionOrNull() ?: IllegalStateException("Profile counts update failed")
        }
    }

    private fun enqueuePendingFullSyncAsync(uid: String) {
        if (activeUid != null && activeUid != uid) return
        scope.launch {
            if (preferences.isAccountDeletionPending(uid)) return@launch
            preferences.enqueuePendingCloudSync(uid)
            flushPendingSyncInternal(uid = uid, reason = "retry")
        }
    }

    fun pushSavedAnimeAsync(entity: SavedAnimeEntity, hadTombstone: Boolean = false) {
        val user = auth.currentUser ?: return
        scope.launch {
            if (preferences.isAccountDeletionPending(user.uid)) return@launch
            val tombstoneKey = SyncTombstoneEntity.keyFor(SyncTombstoneEntity.TYPE_SAVED_ANIME, entity.slug)
            val clearTombstone = hadTombstone || tombstoneKey in knownRemoteTombstoneKeys
            if (!clearTombstone) telemetry.recordSkippedTombstoneDelete()
            updateQueue(user.uid) { q ->
                q.enqueueSavedUpsert(slug = entity.slug, clearTombstone = clearTombstone)
            }
        }
    }

    fun deleteSavedAnimeAsync(slug: String, deletedAtMs: Long = System.currentTimeMillis()) {
        val user = auth.currentUser ?: return
        scope.launch {
            if (preferences.isAccountDeletionPending(user.uid)) return@launch
            updateQueue(user.uid) { q -> q.enqueueSavedDelete(slug = slug, deletedAtMs = deletedAtMs) }
            flushPendingSyncInternal(uid = user.uid, reason = "delete_saved")
        }
    }

    fun clearSavedAnimeAsync(
        deletedSlugs: List<String> = emptyList(),
        deletedAtMs: Long = System.currentTimeMillis(),
    ) {
        val user = auth.currentUser ?: return
        scope.launch {
            if (preferences.isAccountDeletionPending(user.uid)) return@launch
            updateQueue(user.uid) { q -> q.enqueueClearSavedAnime(deletedSlugs = deletedSlugs, deletedAtMs = deletedAtMs) }
            flushPendingSyncInternal(uid = user.uid, reason = "clear_saved")
        }
    }

    fun pushWatchHistoryAsync(entity: WatchHistoryEntity, hadTombstone: Boolean = false) {
        val uid = auth.currentUser?.uid ?: return
        scope.launch {
            if (preferences.isAccountDeletionPending(uid)) return@launch
            telemetry.recordEnqueuedTick()
            val tombstoneKey = SyncTombstoneEntity.keyFor(SyncTombstoneEntity.TYPE_WATCH_HISTORY, entity.key)
            val clearTombstone = hadTombstone || tombstoneKey in knownRemoteTombstoneKeys
            if (!clearTombstone) telemetry.recordSkippedTombstoneDelete()
            updateQueue(uid) { q ->
                q.enqueueHistoryUpsert(entryKey = entity.key, clearTombstone = clearTombstone)
            }
        }
    }

    fun deleteWatchHistoryAsync(entryKey: String, deletedAtMs: Long = System.currentTimeMillis()) {
        val uid = auth.currentUser?.uid ?: return
        scope.launch {
            if (preferences.isAccountDeletionPending(uid)) return@launch
            updateQueue(uid) { q -> q.enqueueHistoryDelete(entryKey = entryKey, deletedAtMs = deletedAtMs) }
            flushPendingSyncInternal(uid = uid, reason = "delete_history")
        }
    }

    fun clearWatchHistoryAsync(
        deletedKeys: List<String> = emptyList(),
        deletedAtMs: Long = System.currentTimeMillis(),
    ) {
        val uid = auth.currentUser?.uid ?: return
        scope.launch {
            if (preferences.isAccountDeletionPending(uid)) return@launch
            updateQueue(uid) { q -> q.enqueueClearHistory(deletedKeys = deletedKeys, deletedAtMs = deletedAtMs) }
            flushPendingSyncInternal(uid = uid, reason = "clear_history")
        }
    }

    fun pushPlaybackSessionAsync(entity: PlaybackSessionEntity) {
        val uid = auth.currentUser?.uid ?: return
        if (entity.watchedDurationMs <= 0L) return
        val sessionKey = PlaybackSessionDoc.deterministicSessionKey(
            slug = entity.slug,
            episodeNumber = entity.episodeNumber,
            startedAtMs = entity.startedAtMs,
        )
        scope.launch {
            if (preferences.isAccountDeletionPending(uid)) return@launch
            updateQueue(uid) { q -> q.enqueuePlaybackSession(sessionKey = sessionKey) }
        }
    }

    fun pushPointClaimsAsync(
        claims: PointClaimsState,
        deltaIds: Set<String> = emptySet(),
    ) {
        val uid = auth.currentUser?.uid?.takeIf { it.isNotBlank() } ?: return
        val repo = communityRepo ?: return
        scope.launch {
            if (preferences.isAccountDeletionPending(uid)) return@launch
            val remoteResult = repo.getPointClaimsOnce(uid)
            if (remoteResult.isFailure) {
                enqueuePendingFullSyncAsync(uid)
                return@launch
            }
            val remoteClaims = remoteResult.getOrNull()
            val pendingDeltas = preferences.getPendingPointDeltasFor(uid)
            val mergeResult = mergePointClaimsWithDeltas(
                remoteClaims = remoteClaims,
                localClaims = claims,
                guestClaims = null,
                localPendingDeltas = pendingDeltas,
            )
            val merged = mergeResult.mergedState
            val result = repo.savePointClaims(uid, merged)
            if (result.isFailure) {
                enqueuePendingFullSyncAsync(uid)
            } else {
                preferences.savePointClaimsFor(uid, merged)
                val toAck = mergeResult.acknowledgedDeltaIds + deltaIds
                if (toAck.isNotEmpty()) {
                    preferences.clearAcknowledgedPendingPointDeltasFor(uid, toAck)
                }
            }
        }
    }

    fun pushSettingsAsync() {
        val user = auth.currentUser ?: return
        scope.launch {
            if (preferences.isAccountDeletionPending(user.uid)) return@launch
            updateQueue(user.uid) { q -> q.enqueueSettings() }
        }
    }
}

internal data class TombstoneMergePlan<L, R>(
    val toUpsertLocal: List<R>,
    val toDeleteLocalKeys: List<String>,
    val toUpsertRemote: List<L>,
    val toDeleteRemoteKeys: List<String>,
    val staleTombstonesToDelete: List<String>,
)

internal fun <L, R> planTombstoneAwareMerge(
    localItems: List<L>,
    remoteItems: List<R>,
    tombstones: Map<String, Long>,
    pushLocalData: Boolean,
    localKeyOf: (L) -> String,
    remoteKeyOf: (R) -> String,
    localUpdatedAtOf: (L) -> Long,
    remoteUpdatedAtOf: (R) -> Long,
): TombstoneMergePlan<L, R> {
    val localByKey = localItems.associateBy(localKeyOf)
    val remoteByKey = remoteItems.associateBy(remoteKeyOf)
    val allKeys = localByKey.keys + remoteByKey.keys

    val toUpsertLocal = mutableListOf<R>()
    val toDeleteLocalKeys = mutableListOf<String>()
    val toUpsertRemote = mutableListOf<L>()
    val toDeleteRemoteKeys = mutableListOf<String>()
    val staleTombstonesToDelete = mutableListOf<String>()

    for (key in allKeys) {
        val local = localByKey[key]
        val remote = remoteByKey[key]
        val deletedAt = tombstones[key]

        val localTs = local?.let(localUpdatedAtOf)
        val remoteTs = remote?.let(remoteUpdatedAtOf)
        val localAlive = local != null && localTs != null && (deletedAt == null || localTs > deletedAt)
        val remoteAlive = remote != null && remoteTs != null && (deletedAt == null || remoteTs > deletedAt)

        if (deletedAt != null) {
            if (localAlive || remoteAlive) {
                // Re-added or re-watched after deletion: item wins and stale tombstone is cleared.
                staleTombstonesToDelete.add(key)
            } else {
                if (local != null) toDeleteLocalKeys.add(key)
                if (remote != null) toDeleteRemoteKeys.add(key)
                continue
            }
        }

        if (remote != null && remoteAlive && (!localAlive || localTs == null || (remoteTs != null && remoteTs > localTs))) {
            toUpsertLocal.add(remote)
        }
        if (pushLocalData && local != null && localAlive && (!remoteAlive || remoteTs == null || (localTs != null && localTs > remoteTs))) {
            toUpsertRemote.add(local)
        }
    }

    return TombstoneMergePlan(
        toUpsertLocal = toUpsertLocal,
        toDeleteLocalKeys = toDeleteLocalKeys,
        toUpsertRemote = toUpsertRemote,
        toDeleteRemoteKeys = toDeleteRemoteKeys,
        staleTombstonesToDelete = staleTombstonesToDelete,
    )
}

internal data class PointClaimsMergeResult(
    val mergedState: PointClaimsState,
    val acknowledgedDeltaIds: Set<String>,
)

internal fun mergePointClaimsWithDeltas(
    remoteClaims: PointClaimsState?,
    localClaims: PointClaimsState,
    guestClaims: PointClaimsState?,
    localPendingDeltas: List<PendingPointClaimDelta> = emptyList(),
): PointClaimsMergeResult {
    val parts = listOfNotNull(remoteClaims, localClaims, guestClaims)
    val mergedEpisodes = parts.flatMap { it.claimedEpisodeKeys }.toSet()
    val mergedCompleted = parts.flatMap { it.claimedCompletedSlugs }.toSet()
    val mergedSaved = parts.flatMap { it.claimedSavedSlugs }.toSet()

    val latestDailyPart = parts
        .filter { it.dailyDateKey.isNotBlank() }
        .maxByOrNull { it.dailyDateKey }
    val activeDateKey = latestDailyPart?.dailyDateKey.orEmpty()

    if (remoteClaims == null || localPendingDeltas.isEmpty()) {
        val maxDailyEarned = if (activeDateKey.isNotEmpty()) {
            parts.filter { it.dailyDateKey == activeDateKey }.maxOfOrNull { it.dailyEarnedPoints } ?: 0
        } else {
            0
        }
        return PointClaimsMergeResult(
            mergedState = PointClaimsState(
                claimedEpisodeKeys = mergedEpisodes,
                claimedCompletedSlugs = mergedCompleted,
                claimedSavedSlugs = mergedSaved,
                dailyDateKey = activeDateKey,
                dailyEarnedPoints = maxDailyEarned.coerceIn(0, 100_000),
                lifetimeEarnedPoints = (parts.maxOfOrNull { it.lifetimeEarnedPoints } ?: 0).coerceIn(0, 10_000_000),
                updatedAtMs = parts.maxOfOrNull { it.updatedAtMs } ?: System.currentTimeMillis(),
            ),
            acknowledgedDeltaIds = if (remoteClaims != null) {
                localPendingDeltas.map { it.compositeId }.toSet()
            } else {
                emptySet()
            },
        )
    }

    var lifetimeAdd = 0
    var dailyAdd = 0
    val ackedIds = mutableSetOf<String>()
    val seenKeys = mutableSetOf<String>()

    localPendingDeltas.forEach { delta ->
        if (!seenKeys.add(delta.compositeId)) {
            ackedIds.add(delta.compositeId)
            return@forEach
        }
        val alreadyClaimedRemotely = when (delta.kind) {
            PendingPointClaimDelta.KIND_EPISODE -> delta.claimKey in remoteClaims.claimedEpisodeKeys
            PendingPointClaimDelta.KIND_COMPLETED -> delta.claimKey in remoteClaims.claimedCompletedSlugs
            PendingPointClaimDelta.KIND_SAVED -> delta.claimKey in remoteClaims.claimedSavedSlugs
            else -> true
        }
        if (!alreadyClaimedRemotely && delta.points > 0) {
            lifetimeAdd += delta.points
            if (activeDateKey.isNotEmpty() && delta.dateKey == activeDateKey) {
                dailyAdd += delta.points
            }
        }
        ackedIds.add(delta.compositeId)
    }

    val baseLifetime = remoteClaims.lifetimeEarnedPoints.coerceAtLeast(0)
    val mergedLifetime = maxOf(
        baseLifetime + lifetimeAdd,
        localClaims.lifetimeEarnedPoints.coerceAtLeast(0),
        guestClaims?.lifetimeEarnedPoints?.coerceAtLeast(0) ?: 0,
    ).coerceIn(0, 10_000_000)

    val remoteDailyForActive = if (remoteClaims.dailyDateKey == activeDateKey) {
        remoteClaims.dailyEarnedPoints.coerceAtLeast(0)
    } else {
        0
    }
    val localDailyForActive = if (localClaims.dailyDateKey == activeDateKey) {
        localClaims.dailyEarnedPoints.coerceAtLeast(0)
    } else {
        0
    }
    val guestDailyForActive = if (guestClaims?.dailyDateKey == activeDateKey) {
        guestClaims.dailyEarnedPoints.coerceAtLeast(0)
    } else {
        0
    }
    val mergedDaily = if (activeDateKey.isNotEmpty()) {
        maxOf(remoteDailyForActive + dailyAdd, localDailyForActive, guestDailyForActive).coerceIn(0, 100_000)
    } else {
        0
    }

    return PointClaimsMergeResult(
        mergedState = PointClaimsState(
            claimedEpisodeKeys = mergedEpisodes,
            claimedCompletedSlugs = mergedCompleted,
            claimedSavedSlugs = mergedSaved,
            dailyDateKey = activeDateKey,
            dailyEarnedPoints = mergedDaily,
            lifetimeEarnedPoints = mergedLifetime,
            updatedAtMs = maxOf(
                parts.maxOfOrNull { it.updatedAtMs } ?: 0L,
                System.currentTimeMillis(),
            ),
        ),
        acknowledgedDeltaIds = ackedIds,
    )
}
