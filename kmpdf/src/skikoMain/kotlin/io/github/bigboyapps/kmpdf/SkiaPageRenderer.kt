package io.github.bigboyapps.kmpdf

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import kotlin.time.Duration

/** A page rendered with Skia. The caller owns [image] and must close it. */
internal class SkiaRenderedPage(val image: Image, val textLines: List<PageTextLine>)

/**
 * Renders a page offscreen with Skia, producing frames until its content is ready, and collects its text.
 *
 * The page is rendered with Compose's [ImageComposeScene], which also reports the scene's semantics tree.
 * That tree is where each Text's layout comes from.
 *
 * @throws PdfContentTimeoutException when [PdfContentLoading] is still true after [contentTimeout].
 */
internal suspend fun renderPageImage(
    content: @Composable () -> Unit,
    widthPx: Int,
    heightPx: Int,
    density: Density,
    contentTimeout: Duration,
    collectText: Boolean = true
): SkiaRenderedPage {
    val tracker = PdfContentTracker()
    val scene = ImageComposeScene(
        width = widthPx,
        height = heightPx,
        density = density,
        coroutineContext = Dispatchers.Unconfined
    )
    try {
        scene.setContent {
            CompositionLocalProvider(LocalPdfContentTracker provides tracker) {
                content()
            }
        }

        val readiness = PageReadiness(contentTimeout)
        var frameTimeNanos = 0L
        var image = scene.render(frameTimeNanos)
        try {
            while (readiness.needsAnotherFrame(tracker.isLoading, scene.hasInvalidations())) {
                // Let effects, animations, and asynchronous loading make progress before the next frame
                delay(FRAME_DELAY_MS)
                frameTimeNanos += FRAME_NANOS
                val next = scene.render(frameTimeNanos)
                image.close()
                image = next
            }
            val textLines = if (collectText) {
                scene.semanticsOwners.flatMap { it.pageTextLines(widthPx, heightPx) }
            } else {
                emptyList()
            }
            return SkiaRenderedPage(image, textLines)
        } catch (e: Throwable) {
            image.close()
            throw e
        }
    } finally {
        scene.close()
    }
}

/** Measures how tall each of [contents] is at [widthPx] with no height limit, once they're ready. */
internal suspend fun measureContentHeightsPx(
    contents: List<@Composable () -> Unit>,
    widthPx: Int,
    density: Density,
    contentTimeout: Duration
): List<Int> {
    var heightsPx = emptyList<Int>()
    renderPageImage(
        { MeasureContentHeights(contents) { heightsPx = it } },
        widthPx,
        1,
        density,
        contentTimeout,
        collectText = false
    ).image.close()
    return heightsPx
}

/** Renders pages with Skia; platforms add compression and saving. */
internal abstract class SkiaPdfPlatform : PdfPlatform {
    private val density = Density(PAGE_RENDER_SCALE)

    override suspend fun measureContentHeightsPx(
        contents: List<@Composable () -> Unit>,
        widthPx: Int,
        contentTimeout: Duration
    ): List<Int> = measureContentHeightsPx(contents, widthPx, density, contentTimeout)

    override suspend fun renderPage(
        content: @Composable () -> Unit,
        widthPx: Int,
        heightPx: Int,
        contentTimeout: Duration
    ): RenderedPage {
        val rendered = renderPageImage(content, widthPx, heightPx, density, contentTimeout)
        try {
            return RenderedPage(rendered.image.toRgbOnWhite(), widthPx, heightPx, rendered.textLines)
        } finally {
            rendered.image.close()
        }
    }
}

/** Reads the image as RGB bytes, flattening transparent areas onto a white page. */
internal fun Image.toRgbOnWhite(): ByteArray {
    val bitmap = Bitmap()
    try {
        bitmap.allocPixels(ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.PREMUL))
        check(readPixels(bitmap, 0, 0)) { "Failed to read rendered page pixels" }
        val rgba = bitmap.readPixels() ?: error("Failed to read rendered page pixels")

        val rgb = ByteArray(width * height * 3)
        var src = 0
        var dst = 0
        while (dst < rgb.size) {
            // With premultiplied alpha, compositing over white is color + (255 - alpha)
            val background = 255 - (rgba[src + 3].toInt() and 0xFF)
            rgb[dst] = ((rgba[src].toInt() and 0xFF) + background).toByte()
            rgb[dst + 1] = ((rgba[src + 1].toInt() and 0xFF) + background).toByte()
            rgb[dst + 2] = ((rgba[src + 2].toInt() and 0xFF) + background).toByte()
            src += 4
            dst += 3
        }
        return rgb
    } finally {
        bitmap.close()
    }
}
