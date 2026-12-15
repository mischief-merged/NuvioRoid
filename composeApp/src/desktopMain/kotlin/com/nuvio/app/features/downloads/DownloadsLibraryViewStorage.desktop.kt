package com.nuvio.app.features.downloads

import com.nuvio.app.core.storage.DesktopStorage

internal actual object DownloadsLibraryViewStorage {
    private val store = DesktopStorage.store("nuvio_downloads_view")

    actual fun load(): String? = store.getString("library_view")

    actual fun save(name: String) {
        store.putString("library_view", name)
    }
}
