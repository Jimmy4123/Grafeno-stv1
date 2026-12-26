package com.example.data.remote.firebase

import com.example.domain.model.PublicUserProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ProfilesPageResult<C>(
    val profiles: List<PublicUserProfile>,
    val nextCursor: C?,
    val hasMore: Boolean,
)

data class PaginatedProfilesState(
    val profiles: List<PublicUserProfile> = emptyList(),
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val hasMore: Boolean = false,
    val errorMessage: String? = null,
    val lastLoadedAtMs: Long = 0L,
) {
    fun toCommunityLoadState(): CommunityLoadState<List<PublicUserProfile>> = when {
        isLoading && profiles.isEmpty() -> CommunityLoadState.Loading
        errorMessage != null && profiles.isEmpty() -> CommunityLoadState.Error(errorMessage)
        else -> CommunityLoadState.Success(profiles)
    }
}

/**
 * Shared one-shot cursor paginator with a 5-minute in-memory TTL cache.
 * Replaces continuous realtime snapshot listeners across Community, Economy, and Admin
 * directories so switching tabs reuses the cached page with 0 extra Firestore reads.
 */
class PaginatedProfilesController<C>(
    val pageSize: Long = DEFAULT_PAGE_SIZE,
    val cacheTtlMs: Long = DEFAULT_CACHE_TTL_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val fetcher: suspend (pageSize: Long, cursor: C?) -> Result<ProfilesPageResult<C>>,
) {
    companion object {
        const val DEFAULT_PAGE_SIZE = 25L
        const val DEFAULT_CACHE_TTL_MS = 5L * 60_000L
    }

    private val mutex = Mutex()
    private val _state = MutableStateFlow(PaginatedProfilesState())
    val state: StateFlow<PaginatedProfilesState> = _state.asStateFlow()

    private var cursor: C? = null
    private var fetchCallsCount: Int = 0

    fun totalFetchCalls(): Int = fetchCallsCount

    fun isCacheValid(nowMs: Long = clockMs()): Boolean {
        val snap = _state.value
        if (snap.lastLoadedAtMs <= 0L || snap.profiles.isEmpty() && snap.errorMessage != null) return false
        return (nowMs - snap.lastLoadedAtMs) in 0L until cacheTtlMs
    }

    suspend fun loadFirstPage(forceRefresh: Boolean = false) {
        mutex.withLock {
            val current = _state.value
            val now = clockMs()
            if (!forceRefresh && isCacheValid(now)) {
                return
            }
            if (current.isLoading) return

            _state.value = current.copy(
                isLoading = true,
                isLoadingMore = false,
                errorMessage = null,
            )
            fetchCallsCount += 1
            val result = fetcher(pageSize, null)
            result.fold(
                onSuccess = { page ->
                    val deduped = deduplicateProfiles(page.profiles)
                    cursor = page.nextCursor
                    _state.value = PaginatedProfilesState(
                        profiles = deduped,
                        isLoading = false,
                        isLoadingMore = false,
                        hasMore = page.hasMore && page.nextCursor != null,
                        errorMessage = null,
                        lastLoadedAtMs = clockMs(),
                    )
                },
                onFailure = { error ->
                    _state.value = _state.value.copy(
                        isLoading = false,
                        isLoadingMore = false,
                        errorMessage = error.localizedMessage ?: "No se pudo cargar el directorio de usuarios.",
                    )
                },
            )
        }
    }

    suspend fun loadNextPage() {
        mutex.withLock {
            val current = _state.value
            val nextCursor = cursor
            if (current.isLoading || current.isLoadingMore || !current.hasMore || nextCursor == null) {
                return
            }

            _state.value = current.copy(isLoadingMore = true, errorMessage = null)
            fetchCallsCount += 1
            val result = fetcher(pageSize, nextCursor)
            result.fold(
                onSuccess = { page ->
                    val merged = deduplicateProfiles(current.profiles + page.profiles)
                    cursor = page.nextCursor
                    _state.value = current.copy(
                        profiles = merged,
                        isLoading = false,
                        isLoadingMore = false,
                        hasMore = page.hasMore && page.nextCursor != null,
                        errorMessage = null,
                        lastLoadedAtMs = clockMs(),
                    )
                },
                onFailure = { error ->
                    _state.value = current.copy(
                        isLoadingMore = false,
                        errorMessage = error.localizedMessage ?: "No se pudieron cargar más perfiles.",
                    )
                },
            )
        }
    }

    fun invalidateCache() {
        cursor = null
        _state.value = _state.value.copy(lastLoadedAtMs = 0L)
    }

    private fun deduplicateProfiles(items: List<PublicUserProfile>): List<PublicUserProfile> {
        val byId = LinkedHashMap<String, PublicUserProfile>(items.size)
        for (item in items) {
            if (item.userId.isNotBlank()) {
                byId[item.userId] = item
            }
        }
        return byId.values.toList()
    }
}
