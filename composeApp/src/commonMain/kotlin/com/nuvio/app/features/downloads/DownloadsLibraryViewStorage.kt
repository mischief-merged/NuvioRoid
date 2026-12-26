package com.nuvio.app.features.downloads

/** Keeps the name of the chosen layout of the Downloads library between launches. */
internal expect object DownloadsLibraryViewStorage {
    fun load(): String?
    fun save(name: String)
}
