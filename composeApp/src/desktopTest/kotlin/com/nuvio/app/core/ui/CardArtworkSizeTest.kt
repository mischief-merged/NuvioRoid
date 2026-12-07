package com.nuvio.app.core.ui

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createComposeRule
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.request.SuccessResult
import coil3.size.Size
import kotlinx.coroutines.runBlocking
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import org.junit.Rule
import kotlin.test.*

class CardArtworkSizeTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun real_card_requests_follow_layout_pixels_after_a_display_scale_change() {
        val file = Files.createTempFile("card-size-", ".png").toFile()
        ImageIO.write(BufferedImage(1200, 1800, BufferedImage.TYPE_INT_RGB), "png", file)
        val result = AtomicReference<SuccessResult?>()
        val loader = ImageLoader.Builder(PlatformContext.INSTANCE).build()
        var scale by mutableStateOf(1f)
        var cardWidth by mutableStateOf(100.dp)
        var cardHeight by mutableStateOf(150.dp)
        try {
            compose.setContent {
                CompositionLocalProvider(LocalDensity provides Density(scale)) {
                    val image = rememberCardImageModel(file.toURI().toString())
                    NuvioAsyncImage(
                        model = image.request,
                        contentDescription = null,
                        modifier = Modifier.size(cardWidth, cardHeight).then(image.modifier),
                        contentScale = ContentScale.Crop,
                        imageLoader = loader,
                        onSuccess = { result.set(it.result) },
                    )
                }
            }
            fun awaitSize(expected: Size) {
                compose.waitUntil(10_000) {
                    result.get()?.let { runBlocking { it.request.sizeResolver.size() } == expected } == true
                }
            }
            awaitSize(Size(100, 150))
            compose.runOnIdle { result.set(null); scale = 2f }
            awaitSize(Size(200, 300))
            val decoded = result.get()!!.image
            assertTrue(decoded.width <= 400 && decoded.height <= 600,
                "decoded the full ${decoded.width}x${decoded.height} image for a 200x300 card")
            compose.runOnIdle { result.set(null); cardWidth = 160.dp; cardHeight = 90.dp }
            awaitSize(Size(320, 180))
        } finally {
            loader.shutdown()
            file.delete()
        }
    }
}
