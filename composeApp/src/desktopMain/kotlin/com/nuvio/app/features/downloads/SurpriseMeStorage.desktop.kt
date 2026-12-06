package com.nuvio.app.features.downloads

import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.core.storage.ProfileScopedKey

internal actual object SurpriseMeStorage {
    private val store = DesktopStorage.store("nuvio_surprise_me")

    actual fun loadPayload(profileId: Int): String? =
        store.getString(ProfileScopedKey.of("surprise_me", profileId))

    actual fun loadFreshPayload(profileId: Int): String? =
        store.getFreshString(ProfileScopedKey.of("surprise_me", profileId))

    actual fun savePayload(profileId: Int, payload: String) {
        try {
            store.putString(ProfileScopedKey.of("surprise_me", profileId), payload)
        } catch (error: Throwable) {
            store.clearInMemory()
            throw error
        }
    }

    actual fun saveUnreadablePayload(profileId: Int, payload: String) {
        store.putString(ProfileScopedKey.of("surprise_me_unreadable", profileId), payload)
    }

    actual fun syncPayload(): Boolean = store.sync()
}
