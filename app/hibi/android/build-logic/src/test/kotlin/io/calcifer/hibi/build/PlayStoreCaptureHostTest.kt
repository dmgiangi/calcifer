package io.calcifer.hibi.build

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import javax.imageio.ImageIO

object PlayStoreCaptureHostTest {
    @JvmStatic
    fun main(args: Array<String>) {
        val directory = Files.createTempDirectory("hibi-play-capture-test-").toFile()
        try {
            val output = directory.resolve("output")
            val screen = BufferedImage(1080, 1920, BufferedImage.TYPE_INT_ARGB).apply {
                createGraphics().let { g ->
                    g.color = java.awt.Color(0xE5F3E6)
                    g.fillRect(0, 0, width, height)
                    g.dispose()
                }
            }
            fun png(image: BufferedImage) = ByteArrayOutputStream().apply { check(ImageIO.write(image, "png", this)) }.toByteArray()
            val input = png(screen)
            fun rejected(message: String, action: () -> Unit) {
                val error = runCatching(action).exceptionOrNull()
                check(error is IllegalStateException && message in error.message.orEmpty()) { "Expected rejection: $message; got $error" }
                check(!output.exists() && directory.listFiles()?.isEmpty() == true) { "Partial or stale capture escaped staging" }
            }
            fun complete() = publishPlayScreenshots(output) { staging ->
                for (locale in listOf("it-IT", "en-US")) {
                    val screenshots = staging.resolve("$locale/screenshots").apply { mkdirs() }
                    for (name in playScreenshots) savePlayScreenshot(input, screenshots.resolve("$name.png"))
                }
            }
            complete()
            val normalized = output.resolve("it-IT/screenshots/01-spaces.png").readBytes()
            check(normalized[25].toInt() == 2) // PNG IHDR truecolor, without alpha.
            val image = ImageIO.read(normalized.inputStream())
            check(image.width == 1080 && image.height == 1920 && image.getRGB(500, 800) == 0xFFE5F3E6.toInt())
            complete()
            check(normalized.contentEquals(output.resolve("en-US/screenshots/04-quantity.png").readBytes()))
            rejected("Incomplete Play screenshot set") { publishPlayScreenshots(output) {} }
            for (invalid in listOf(byteArrayOf(1, 2, 3), png(BufferedImage(1920, 1080, BufferedImage.TYPE_INT_RGB)))) {
                rejected("Invalid capture") {
                    publishPlayScreenshots(output) { savePlayScreenshot(invalid, it.resolve("wrong.png")) }
                }
            }
            screen.setRGB(0, 0, 0)
            rejected("Unexpected transparency") {
                publishPlayScreenshots(output) { savePlayScreenshot(png(screen), it.resolve("alpha.png")) }
            }
            rejected("dismiss overlays") {
                publishPlayScreenshots(output) {
                    it.resolve("partial.png").writeBytes(normalized)
                    checkPlayCapture(WidgetTest("HibiSpacesTest", "captureEnglishPlayListing"), WidgetCommandResult(0,
                        "A system window covers Hibi; dismiss overlays before capturing".toByteArray()))
                }
            }
            println("PASS: Play Store RGB encoding, invalid and incomplete captures, and failed instrumentation cleanup")
        } finally {
            directory.deleteRecursively()
        }
    }
}
