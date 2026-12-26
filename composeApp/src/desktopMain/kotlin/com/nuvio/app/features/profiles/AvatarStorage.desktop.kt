package com.nuvio.app.features.profiles

import com.nuvio.app.core.storage.DesktopStorage

internal actual object AvatarStorage {
    private val store = DesktopStorage.store("nuvio_avatars")

    actual fun loadPayload(): String? = store.getString("avatars")

    actual fun savePayload(payload: String, generation: Long) {
        DesktopStorage.withStoreFlight {
            if (!AvatarRepository.saveStillCurrent(generation)) return@withStoreFlight
            store.putString("avatars", payload)
        }
    }
}
