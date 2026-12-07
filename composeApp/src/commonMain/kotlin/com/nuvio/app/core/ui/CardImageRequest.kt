package com.nuvio.app.core.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import coil3.compose.LocalPlatformContext
import coil3.size.Size
import coil3.PlatformContext
import coil3.request.ImageRequest
import coil3.size.SizeResolver
import com.nuvio.app.core.poster.CustomPosterFallbackInterceptor

internal fun cardImageRequest(
    context: PlatformContext,
    url: String,
    size: SizeResolver,
    fallbackUrl: String? = null,
): ImageRequest = ImageRequest.Builder(context)
    .data(url)
    .size(size)
    .apply {
        if (!fallbackUrl.isNullOrBlank() && fallbackUrl != url) {
            memoryCacheKeyExtras(mapOf(CustomPosterFallbackInterceptor.FALLBACK_URL_KEY to fallbackUrl))
        }
    }
    .build()

internal data class CardImageModel(val request: ImageRequest?, val modifier: Modifier)

/** Layout sizes are physical pixels, including display scale and window resizing. */
@Composable
internal fun rememberCardImageModel(url: String, fallbackUrl: String? = null): CardImageModel {
    val context = LocalPlatformContext.current
    var pixels by remember { mutableStateOf(IntSize.Zero) }
    val modifier = remember { Modifier.onSizeChanged { pixels = it } }
    val request = remember(context, url, fallbackUrl, pixels) {
        if (pixels.width <= 0 || pixels.height <= 0) null
        else cardImageRequest(context, url, SizeResolver(Size(pixels.width, pixels.height)), fallbackUrl)
    }
    return CardImageModel(request, modifier)
}
