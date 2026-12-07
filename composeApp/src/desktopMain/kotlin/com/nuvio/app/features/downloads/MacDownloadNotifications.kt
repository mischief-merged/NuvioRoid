package com.nuvio.app.features.downloads

/** The bundle owns one listener while its window runtime is alive. */
internal interface MacDownloadNotificationListener {
    fun canPresent(identifier: String): Boolean
    fun openDownloads()
}

internal object MacDownloadNotifications {
    external fun install(listener: MacDownloadNotificationListener): Boolean
    external fun uninstall()
    external fun refreshAuthorization()
    external fun authorization(): Int
    external fun requestAuthorization(identifier: String)
    external fun post(identifier: String, title: String, body: String)
}
