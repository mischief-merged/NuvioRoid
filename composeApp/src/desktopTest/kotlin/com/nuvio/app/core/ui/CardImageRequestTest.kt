package com.nuvio.app.core.ui

import coil3.PlatformContext
import coil3.size.Size
import coil3.size.SizeResolver
import com.nuvio.app.core.poster.CustomPosterFallbackInterceptor
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class CardImageRequestTest {
    @Test
    fun poster_and_thumbnail_requests_carry_the_card_pixel_size() = runBlocking {
        for ((width, height) in listOf(180 to 270, 320 to 180)) {
            for (scale in listOf(1, 2)) {
                val size = Size(width * scale, height * scale)
                val request = cardImageRequest(PlatformContext.INSTANCE, "https://example.invalid/card.jpg", SizeResolver(size))
                assertEquals(size, request.sizeResolver.size())
            }
        }
    }

    @Test
    fun custom_poster_fallback_is_preserved() {
        val request = cardImageRequest(PlatformContext.INSTANCE, "custom", SizeResolver(Size(180, 270)), "fallback")
        assertEquals("fallback", request.memoryCacheKeyExtras[CustomPosterFallbackInterceptor.FALLBACK_URL_KEY])
    }
}
