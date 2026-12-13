package com.nuvio.app.core.ui

import coil3.ComponentRegistry
import coil3.ImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.CacheStrategy
import coil3.network.NetworkFetcher
import coil3.request.crossfade
import com.nuvio.app.core.memory.imageMemoryBudget
import okio.FileSystem

private const val ImageDiskCacheBytes = 512L * 1024 * 1024

// All desktop image loaders draw from one budget, including badges.
private val platformImageCache = lazy {
    MemoryCache.Builder().maxSizeBytes(imageMemoryBudget(Runtime.getRuntime().maxMemory())).build()
}

// One disk cache for every desktop loader: two caches must not open the same folder.
private val platformImageDiskCache = lazy {
    DiskCache.Builder()
        .directory(FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "coil3_desktop_image_cache")
        .maxSizeBytes(ImageDiskCacheBytes)
        .build()
}

internal fun trimImageMemoryCaches() {
    if (platformImageCache.isInitialized()) runCatching { platformImageCache.value.clear() }
}

internal actual val platformProvidesImageLoader: Boolean = false

internal actual fun ImageLoader.Builder.configurePlatformImageLoader(): ImageLoader.Builder {
    // Disable multi-frame alpha crossfades on desktop so scrolling through poster rows does not
    // continuously composite dozens of transitioning image layers on top of scroll frames.
    return crossfade(false)
        .memoryCache { platformImageCache.value }
        .diskCache { platformImageDiskCache.value }
}

internal actual fun ComponentRegistry.Builder.addPlatformDecoders() {
    // The guarded OkHttp client keeps certificate checks, the private-address block and the size cap.
    // Disk-cache hits are served directly, without revalidation.
    add(
        NetworkFetcher.Factory(
            networkClient = { BoundedArtworkClient() },
            cacheStrategy = { CacheStrategy.DEFAULT },
        ),
    )
    add(SkiaGifDecoder.Factory())
    add(SvgEmbeddedImageDecoder.Factory())
    add(HighQualitySkiaImageDecoder.Factory())
}
