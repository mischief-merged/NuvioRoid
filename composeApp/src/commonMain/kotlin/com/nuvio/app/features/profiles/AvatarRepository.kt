package com.nuvio.app.features.profiles

import co.touchlab.kermit.Logger
import com.nuvio.app.core.network.ServerConfigurationRepository
import com.nuvio.app.core.network.SupabaseProvider
import com.nuvio.app.features.membership.CosmeticEntitlement
import com.nuvio.app.features.membership.MemberAccessRepository
import com.nuvio.app.features.membership.MemberAssetStorage
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.rpc
import io.github.jan.supabase.storage.storage
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private const val MemberAvatarBucket = "membership-profile-avatars"
private val AvatarCatalogRefreshInterval = 15.minutes

@Serializable
private data class StoredAvatarCatalogPayload(
    val items: List<AvatarCatalogItem> = emptyList(),
    val memberItems: List<MemberAvatarCatalogItem> = emptyList(),
)

@Serializable
private data class MemberAvatarCatalogItem(
    val id: String,
    @SerialName("display_name") val displayName: String,
    @SerialName("storage_path") val storagePath: String,
    val category: String,
    @SerialName("sort_order") val sortOrder: Int = 0,
    @SerialName("bg_color") val bgColor: String? = null,
    @SerialName("asset_version") val assetVersion: Int,
)

internal fun availableAvatarCatalog(
    standardCatalog: List<AvatarCatalogItem>,
    memberCatalog: List<AvatarCatalogItem>,
    hasMemberAccess: Boolean,
): List<AvatarCatalogItem> = standardCatalog + if (hasMemberAccess) memberCatalog else emptyList()

object AvatarRepository {
    private val scopeLock = SynchronizedObject()
    private var scopeJob = SupervisorJob()
    private var scope = CoroutineScope(scopeJob + Dispatchers.Default)
    private val catalogLock = SynchronizedObject()
    private var catalogGeneration = 0L
    private val log = Logger.withTag("AvatarRepository")

    /**
     * Test seam. Runs after a catalog payload is built and before that payload is written.
     * The number is the catalog generation the payload belongs to.
     */
    internal var beforeAvatarPayloadSaveForTest: ((Long, String) -> Unit)? = null
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _avatars = MutableStateFlow<List<AvatarCatalogItem>>(emptyList())
    val avatars: StateFlow<List<AvatarCatalogItem>> = _avatars.asStateFlow()

    private var standardCatalog = emptyList<AvatarCatalogItem>()
    private var memberCatalog = emptyList<AvatarCatalogItem>()
    private var memberCatalogMetadata = emptyList<MemberAvatarCatalogItem>()
    private var standardLoaded = false
    private var cacheHydrated = false
    private var accessObserverStarted = false
    private var standardFetchInFlight = false
    private var memberFetchInFlight = false
    private var hasMemberAccess = false
    private var lastStandardRefresh: TimeMark? = null
    private var lastMemberRefresh: TimeMark? = null

    suspend fun shareableImageUrl(profile: NuvioProfile): String? {
        val storage = "${ServerConfigurationRepository.active.value.backendUrl}/storage/v1/object/"
        normalizedAvatarUrl(profile.avatarUrl)?.let { url -> return url.takeIf { it.startsWith(storage) } }
        val avatar = profile.avatarId?.let { id -> avatars.value.firstOrNull { it.id == id } } ?: return null
        if (!avatar.memberOnly) return avatar.storagePath.takeIf { it.isNotBlank() }?.let(::avatarStorageUrl)
        return try {
            SupabaseProvider.client.storage[MemberAvatarBucket].createSignedUrl(avatar.storagePath, 1.days)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            log.w(error) { "Unable to share supporter avatar ${avatar.id}" }
            null
        }
    }

    suspend fun fetchAvatars() {
        hydrateFromCacheIfNeeded()
        ensureMemberAccessObserver()
        if (standardLoaded && standardCatalog.isNotEmpty()) {
            publishCatalog()
            return
        }
        fetchStandardCatalog()
    }

    suspend fun refreshAvatars(force: Boolean = false) {
        hydrateFromCacheIfNeeded()
        ensureMemberAccessObserver()
        if (force || isRefreshDue(lastStandardRefresh)) {
            fetchStandardCatalog()
        }
        if (hasMemberAccess && (force || isRefreshDue(lastMemberRefresh))) {
            fetchMemberCatalog()
        }
    }

    private fun isRefreshDue(lastRefresh: TimeMark?): Boolean =
        lastRefresh == null || lastRefresh.elapsedNow() >= AvatarCatalogRefreshInterval

    private fun hydrateFromCacheIfNeeded() {
        if (cacheHydrated) return
        cacheHydrated = true

        val payload = AvatarStorage.loadPayload().orEmpty().trim()
        if (payload.isEmpty()) return

        val stored = runCatching {
            json.decodeFromString<StoredAvatarCatalogPayload>(payload)
        }.getOrNull() ?: return

        standardCatalog = stored.items
            .filter { it.isActive }
            .sortedWith(compareBy({ it.category }, { it.sortOrder }))
        memberCatalogMetadata = stored.memberItems
        memberCatalog = memberCatalogMetadata
            .mapNotNull(::loadCachedMemberAvatar)
            .sortedWith(compareBy({ it.category }, { it.sortOrder }))
        standardLoaded = standardCatalog.isNotEmpty()
        publishCatalog()
    }

    private fun ensureMemberAccessObserver() {
        MemberAccessRepository.ensureStarted()
        val observedScope = synchronized(catalogLock) {
            if (accessObserverStarted) return
            accessObserverStarted = true
            hasMemberAccess = MemberAccessRepository.access.value.entitlements
                .includes(CosmeticEntitlement.PROFILE_AVATARS)
            publishCatalog()
            scope
        }
        if (hasMemberAccess) observedScope.launch { fetchMemberCatalog() }
        observedScope.launch {
            MemberAccessRepository.access.collectLatest { access ->
                val nextAccess = access.entitlements.includes(CosmeticEntitlement.PROFILE_AVATARS)
                val changed = synchronized(catalogLock) {
                    if (nextAccess == hasMemberAccess) return@synchronized false
                    hasMemberAccess = nextAccess
                    if (!nextAccess) publishCatalog()
                    true
                }
                if (changed && nextAccess) fetchMemberCatalog()
            }
        }
    }

    private suspend fun fetchStandardCatalog() {
        val generation = synchronized(catalogLock) {
            if (standardFetchInFlight) return
            standardFetchInFlight = true
            catalogGeneration
        }
        try {
            val result = SupabaseProvider.publicClient.postgrest.rpc("get_avatar_catalog")
            val items = result.decodeList<AvatarCatalogItem>()
            val filtered = items.filter { it.isActive }.sortedWith(
                compareBy({ it.category }, { it.sortOrder }),
            )
            val accepted = synchronized(catalogLock) {
                if (generation != catalogGeneration) return@synchronized false
                standardCatalog = filtered
                standardLoaded = true
                lastStandardRefresh = TimeSource.Monotonic.markNow()
                publishCatalog()
                true
            }
            if (accepted) saveCachedCatalog(generation)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            log.e(error) { "Failed to fetch avatar catalog" }
        } finally {
            synchronized(catalogLock) {
                if (generation == catalogGeneration) standardFetchInFlight = false
            }
        }
    }

    private suspend fun fetchMemberCatalog() {
        val generation = synchronized(catalogLock) {
            if (memberFetchInFlight) return
            memberFetchInFlight = true
            catalogGeneration
        }
        try {
            val remote = SupabaseProvider.client.postgrest
                .rpc("get_member_profile_avatar_catalog")
                .decodeList<MemberAvatarCatalogItem>()
            val accepted = synchronized(catalogLock) {
                if (generation != catalogGeneration) return@synchronized false
                lastMemberRefresh = TimeSource.Monotonic.markNow()
                memberCatalogMetadata = remote
                true
            }
            if (!accepted) return
            saveCachedCatalog(generation)
            val loaded = coroutineScope {
                remote.map { item ->
                    async { loadMemberAvatar(item) }
                }.awaitAll().filterNotNull()
            }.sortedWith(compareBy({ it.category }, { it.sortOrder }))
            synchronized(catalogLock) {
                if (generation != catalogGeneration) return@synchronized
                memberCatalog = loaded
                publishCatalog()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            log.w(error) { "Unable to load supporter avatar catalog" }
        } finally {
            synchronized(catalogLock) {
                if (generation == catalogGeneration) memberFetchInFlight = false
            }
        }
    }

    private suspend fun loadMemberAvatar(item: MemberAvatarCatalogItem): AvatarCatalogItem? {
        return try {
            val cacheKey = memberAvatarCacheKey(item)
            val localImageUrl = MemberAssetStorage.loadProfileAvatar(cacheKey)
                ?: SupabaseProvider.client.storage[MemberAvatarBucket]
                    .downloadAuthenticated(item.storagePath)
                    .let { bytes -> MemberAssetStorage.saveProfileAvatar(cacheKey, bytes) }
                ?: return null
            item.toAvatarCatalogItem(localImageUrl)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            log.w(error) { "Unable to load supporter avatar ${item.id}" }
            null
        }
    }

    private fun loadCachedMemberAvatar(item: MemberAvatarCatalogItem): AvatarCatalogItem? {
        val localImageUrl = MemberAssetStorage.loadProfileAvatar(memberAvatarCacheKey(item)) ?: return null
        return item.toAvatarCatalogItem(localImageUrl)
    }

    private fun memberAvatarCacheKey(item: MemberAvatarCatalogItem): String {
        val extension = item.storagePath.substringAfterLast('.', "img")
            .takeIf { it.length in 2..5 && it.all(Char::isLetterOrDigit) }
            ?: "img"
        return "${item.id}-v${item.assetVersion}.$extension"
    }

    private fun MemberAvatarCatalogItem.toAvatarCatalogItem(localImageUrl: String): AvatarCatalogItem =
        AvatarCatalogItem(
            id = id,
            displayName = displayName,
            storagePath = storagePath,
            category = category,
            sortOrder = sortOrder,
            bgColor = bgColor,
            localImageUrl = localImageUrl,
            memberOnly = true,
        )

    private fun saveCachedCatalog(generation: Long) {
        val payload = synchronized(catalogLock) {
            if (generation != catalogGeneration) return
            json.encodeToString(
                StoredAvatarCatalogPayload(
                    items = standardCatalog,
                    memberItems = memberCatalogMetadata,
                ),
            )
        }
        beforeAvatarPayloadSaveForTest?.invoke(generation, payload)
        AvatarStorage.savePayload(payload, generation)
    }

    /** True only when [generation] is still the catalog this save may write. */
    internal fun saveStillCurrent(generation: Long): Boolean = synchronized(catalogLock) {
        generation >= 0L && generation == catalogGeneration
    }

    internal fun resetForTest() {
        val previous = synchronized(scopeLock) {
            scopeJob.also {
                scopeJob = SupervisorJob()
                scope = CoroutineScope(scopeJob + Dispatchers.Default)
            }
        }
        previous.cancel()
        synchronized(catalogLock) {
            catalogGeneration += 1L
            clearCatalogLocked()
        }
        runBlocking { previous.join() }
        synchronized(catalogLock) { clearCatalogLocked() }
    }

    private fun clearCatalogLocked() {
        standardCatalog = emptyList()
        memberCatalog = emptyList()
        memberCatalogMetadata = emptyList()
        standardLoaded = false
        cacheHydrated = false
        accessObserverStarted = false
        standardFetchInFlight = false
        memberFetchInFlight = false
        hasMemberAccess = false
        lastStandardRefresh = null
        lastMemberRefresh = null
        _avatars.value = emptyList()
    }

    private fun publishCatalog() {
        _avatars.value = availableAvatarCatalog(
            standardCatalog = standardCatalog,
            memberCatalog = memberCatalog,
            hasMemberAccess = hasMemberAccess,
        )
    }
}
