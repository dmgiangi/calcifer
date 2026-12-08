package io.calcifer.hibi.build

import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

internal data class WidgetImageComparison(val width: Int, val height: Int, val changedPixels: Long)

/** Exact RGB comparison; highlight changed or missing pixels over the dimmed actual image. */
internal fun compareWidgetImages(reference: File, actual: File, diffFile: File): WidgetImageComparison {
    val expectedImage = checkNotNull(ImageIO.read(reference)) { "Unreadable reference PNG: $reference" }
    val actualImage = checkNotNull(ImageIO.read(actual)) { "Unreadable capture PNG: $actual" }
    val width = maxOf(expectedImage.width, actualImage.width)
    val height = maxOf(expectedImage.height, actualImage.height)
    val diff = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
    var changed = 0L
    for (y in 0 until height) {
        for (x in 0 until width) {
            val inActual = x < actualImage.width && y < actualImage.height
            val inExpected = x < expectedImage.width && y < expectedImage.height
            val pixel = if (inActual) actualImage.getRGB(x, y) and 0xFFFFFF else 0
            if (inActual && inExpected && pixel == (expectedImage.getRGB(x, y) and 0xFFFFFF)) {
                diff.setRGB(x, y, (pixel and 0xFCFCFC) ushr 2)
            } else {
                diff.setRGB(x, y, 0xFF4081)
                changed++
            }
        }
    }
    if (changed != 0L) check(ImageIO.write(diff, "png", diffFile)) { "Could not write the PNG diff" }
    return WidgetImageComparison(width, height, changed)
}
