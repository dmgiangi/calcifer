package io.calcifer.hibi.build

import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import javax.imageio.ImageIO
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

@DisableCachingByDefault(because = "Runs an offline capture on an explicitly selected disposable emulator")
abstract class CapturePlayStoreScreenshots : DefaultTask() {
    @get:Input abstract val serial: Property<String>
    @get:Input abstract val avdName: Property<String>
    @get:InputFile abstract val adbExecutable: RegularFileProperty
    @get:InputFile abstract val aaptExecutable: RegularFileProperty
    @get:InputFile abstract val apksignerExecutable: RegularFileProperty
    @get:InputFile abstract val appApk: RegularFileProperty
    @get:InputFile abstract val testApk: RegularFileProperty
    @get:OutputDirectory abstract val candidates: DirectoryProperty

    init {
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun capture() {
        val output = candidates.get().asFile
        takeHostLock().use {
            publishPlayScreenshots(output) { staging ->
                val profile = WidgetAvdProfile.API_36
                check(avdName.get() == profile.avdName) { "Set -PhibiAvdProfile=${profile.avdName} for Play capture" }
                check(serial.get().isNotBlank()) { "Set -PhibiEmulatorSerial to the disposable emulator-NNNN serial" }
                val device = WidgetDevice(adbExecutable.get().asFile, serial.get(), profile, WidgetLocale.ENGLISH)
                device.preflightPlayCapture()

                val apk = appApk.get().asFile
                val test = testApk.get().asFile
                val tools = WidgetApkTools(aaptExecutable.get().asFile, apksignerExecutable.get().asFile)
                val metadata = tools.app(apk)
                tools.checkTest(test, metadata.certificate)
                device.withInstalledWidgetApps {
                    device.prepareOffline()
                    device.installFresh(apk, metadata, test, resetLauncher = false)
                    for ((locale, method) in playCaptures) {
                        device.checkOffline()
                        val capture = WidgetTest("HibiSpacesTest", method)
                        val result = device.instrument(capture, "-e", "hibiPlayCapture", "true")
                        checkPlayCapture(capture, result)
                        val directory = staging.resolve("${locale.tag}/screenshots").apply { mkdirs() }
                        for (name in playScreenshots) {
                            val image = device.screenshot("play-${locale.tag.substringBefore('-')}-$name")
                            savePlayScreenshot(image, directory.resolve("$name.png"))
                        }
                    }
                    device.checkOffline()
                }
            }
        }
        logger.lifecycle("Play Store screenshot candidates: {}", output)
    }
}

private val playCaptures = listOf(
    WidgetLocale.ENGLISH to "captureEnglishPlayListing",
    WidgetLocale.ITALIAN to "captureItalianPlayListing",
)
internal val playScreenshots = listOf("01-spaces", "02-list", "03-search", "04-quantity")
private val expectedPaths = playCaptures.flatMap { (locale, _) ->
    playScreenshots.map { "${locale.tag}/screenshots/$it.png" }
}.toSet()
private const val WIDTH = 1080
private const val HEIGHT = 1920
private const val MAX_BYTES = 8 * 1024 * 1024

internal fun checkPlayCapture(test: WidgetTest, result: WidgetCommandResult) {
    check(test.accepts(result)) {
        val hint = listOf("A system window covers Hibi; dismiss overlays before capturing",
            "Hibi's capture window did not settle; close any system overlays and retry").firstOrNull { it in result.text }
            ?: "Check that the AVD is unlocked and inspect the ${test.method} test"
        "${test.simpleClass}#${test.method} did not report one passing test. $hint."
    }
}

internal fun savePlayScreenshot(bytes: ByteArray, target: File) {
    val source = try {
        ImageIO.createImageInputStream(bytes.inputStream()).use { input ->
            val readers = ImageIO.getImageReaders(input)
            if (!readers.hasNext()) null else readers.next().let { reader ->
                try {
                    reader.input = input
                    if (reader.formatName == "png" && reader.getWidth(0) == WIDTH && reader.getHeight(0) == HEIGHT) {
                        reader.read(0)
                    } else null
                } finally {
                    reader.dispose()
                }
            }
        }
    } catch (_: IOException) {
        null
    }
    check(source != null) { "Invalid capture for ${target.name}; expected a 1080x1920 PNG" }
    val pixels = source.getRGB(0, 0, WIDTH, HEIGHT, null, 0, WIDTH)
    check(pixels.all { it ushr 24 == 255 }) { "Unexpected transparency in ${target.name}" }
    val rgb = BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB).apply {
        setRGB(0, 0, WIDTH, HEIGHT, pixels, 0, WIDTH)
    }
    check(ImageIO.write(rgb, "png", target) && target.length() in 1..MAX_BYTES.toLong()) {
        "Could not encode ${target.name} as an RGB PNG under 8 MiB"
    }
}

internal fun publishPlayScreenshots(output: File, capture: (File) -> Unit) {
    check(output.deleteRecursively()) { "Could not invalidate old Play screenshot candidates at $output" }
    Files.createDirectories(output.toPath().parent)
    val staging = Files.createTempDirectory(output.toPath().parent, ".play-store-screenshots-").toFile()
    try {
        capture(staging)
        val found = staging.walkTopDown().filter(File::isFile).map { it.relativeTo(staging).invariantSeparatorsPath }.toSet()
        check(found == expectedPaths) {
            "Incomplete Play screenshot set: missing ${expectedPaths - found}, unexpected ${found - expectedPaths}"
        }
        Files.move(staging.toPath(), output.toPath(), ATOMIC_MOVE)
    } finally {
        staging.deleteRecursively()
    }
}
