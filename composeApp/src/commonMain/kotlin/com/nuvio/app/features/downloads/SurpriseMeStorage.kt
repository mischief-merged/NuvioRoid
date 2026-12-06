package com.nuvio.app.features.downloads

internal expect object SurpriseMeStorage {
    fun loadPayload(profileId: Int): String?
    fun loadFreshPayload(profileId: Int): String?
    fun savePayload(profileId: Int, payload: String)
    fun saveUnreadablePayload(profileId: Int, payload: String)
    fun syncPayload(): Boolean
}
