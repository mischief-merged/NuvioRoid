package com.nuvio.app.features.profiles

import platform.Foundation.NSUserDefaults

actual object AvatarStorage {
    private const val payloadKey = "avatar_catalog_payload"

    actual fun loadPayload(): String? =
        NSUserDefaults.standardUserDefaults.stringForKey(payloadKey)

    actual fun savePayload(payload: String, generation: Long) {
        if (!AvatarRepository.saveStillCurrent(generation)) return
        NSUserDefaults.standardUserDefaults.setObject(payload, forKey = payloadKey)
    }
}