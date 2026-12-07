package com.nuvio.app.features.downloads

/** The bundle owns one listener while its window runtime is alive. */
internal interface MacDownloadNotificationListener {
    fun canPresent(identifier: String): Boolean
    fun openDownloads()
}

internal interface DownloadNotificationNative {
    fun install(listener: MacDownloadNotificationListener): Boolean
    fun uninstall()
    fun refreshAuthorization()
    fun authorization(): Int
    /** A false result can mean another request is pending or permission already changed. */
    fun requestAuthorization(identifier: String): Boolean
    fun authorizationRequestPending(): Boolean
    fun post(identifier: String, title: String, body: String)
}

internal object MacDownloadNotifications : DownloadNotificationNative {
    external override fun install(listener: MacDownloadNotificationListener): Boolean
    external override fun uninstall()
    external override fun refreshAuthorization()
    external override fun authorization(): Int
    external override fun requestAuthorization(identifier: String): Boolean
    external override fun authorizationRequestPending(): Boolean
    external override fun post(identifier: String, title: String, body: String)
}
