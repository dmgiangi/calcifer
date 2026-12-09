package io.calcifer.hibi.build

import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO

/** Dependency-free JVM checks, runnable with JavaExec on the test runtime classpath. */
object WidgetVerificationHostTest {
    @JvmStatic
    fun main(args: Array<String>) {
        val directory = Files.createTempDirectory("hibi-widget-host-test-").toFile()
        try {
            comparePixels(directory)
            requireRealInstrumentationPass()
            readWidgetInstances()
            refuseWrongTargetBeforeMutation(directory)
            println("PASS: widget image comparison, instrumentation verdicts, widget IDs, target and locale preflight")
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun comparePixels(directory: File) {
        val approved = directory.resolve("reference.png")
        val actual = directory.resolve("actual.png")
        val diff = directory.resolve("diff.png")
        val reference = BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB).apply {
            setRGB(0, 0, 0x7CA8FC)
        }
        ImageIO.write(reference, "png", approved)
        val original = approved.readBytes()
        ImageIO.write(reference, "png", actual)
        check(compareWidgetImages(approved, actual, diff) == WidgetImageComparison(2, 2, 0))
        check(!diff.exists())
        // One different pixel and two missing pixels: all three should be highlighted.
        val changed = BufferedImage(1, 2, BufferedImage.TYPE_INT_RGB).apply {
            setRGB(0, 0, 0x7CA8FC)
            setRGB(0, 1, 0x112233)
        }
        ImageIO.write(changed, "png", actual)
        check(compareWidgetImages(approved, actual, diff) == WidgetImageComparison(2, 2, 3))
        val image = checkNotNull(ImageIO.read(diff))
        check(image.getRGB(0, 0) and 0xFFFFFF == 0x1F2A3F)
        for ((x, y) in listOf(1 to 0, 0 to 1, 1 to 1)) {
            check(image.getRGB(x, y) and 0xFFFFFF == 0xFF4081)
        }
        check(original.contentEquals(approved.readBytes()))
    }

    private fun requireRealInstrumentationPass() {
        val test = WidgetTest("Example", "example")
        val verdict = """
            INSTRUMENTATION_STATUS: class=io.calcifer.hibi.demo.Example
            INSTRUMENTATION_STATUS: test=example
            INSTRUMENTATION_STATUS_CODE: 1
            INSTRUMENTATION_STATUS: class=io.calcifer.hibi.demo.Example
            INSTRUMENTATION_STATUS: test=example
            INSTRUMENTATION_STATUS_CODE: 0
            INSTRUMENTATION_RESULT: stream=
            OK (1 test)
            INSTRUMENTATION_CODE: -1
        """.trimIndent()
        fun accepts(log: String, exit: Int = 0) = test.accepts(WidgetCommandResult(exit, log.toByteArray()))
        check(accepts(verdict))
        check(!accepts(verdict, exit = 1))
        check(!accepts(verdict.replace("STATUS_CODE: 0", "STATUS_CODE: -2"))) // failure
        check(!accepts(verdict.replace("STATUS_CODE: 0", "STATUS_CODE: -3"))) // ignored
        check(!accepts(verdict.replace("STATUS_CODE: 0", "STATUS_CODE: -4"))) // assumption failure
        check(!accepts(verdict.replace("INSTRUMENTATION_STATUS_CODE: 0", ""))) // missing
        check(!accepts(verdict.replace("test=example", "test=anotherTest")))
        check(!accepts(verdict.replace("INSTRUMENTATION_CODE: -1", "INSTRUMENTATION_CODE: 0")))
    }

    private fun readWidgetInstances() {
        val dump = """
            Providers:
              [0] provider=Provider{ProviderId{cmp:ComponentInfo{$WIDGET_APP/io.calcifer.hibi.demo.HelloWidgetReceiver}}}
            Widgets:
              [0] id=42
                host=Host{}
                provider=Provider{ProviderId{cmp:ComponentInfo{$WIDGET_APP/io.calcifer.hibi.demo.HelloWidgetReceiver}}}
                views=android.widget.RemoteViews@41e0
              [1] id=43
                provider=Provider{ProviderId{cmp:ComponentInfo{io.other/io.other.HelloWidgetReceiver}}}
                views=android.widget.RemoteViews@2c0
              [2] id=44
                provider=Provider{ProviderId{cmp:ComponentInfo{$WIDGET_APP/io.calcifer.hibi.demo.HelloWidgetReceiver}}}
                views=null
            Grants:
              [0] id=45
        """.trimIndent()
        check(widgetViews(dump) == mapOf(42 to "41e0", 44 to null))
        check(widgetViews(dump.substringBefore("Widgets:")).isEmpty())
    }

    private fun refuseWrongTargetBeforeMutation(directory: File) {
        val calls = directory.resolve("fake-adb-calls")
        val pinnedImage = directory.resolve("pinned-image")
        val adb = directory.resolve("fake-adb").apply {
            writeText("""
                #!/bin/sh
                echo "${'$'}*" >> '${calls.absolutePath}'
                [ "${'$'}1" = '-s' ] && [ "${'$'}2" = 'emulator-5560' ] || exit 2
                case "${'$'}3 ${'$'}4 ${'$'}5" in
                    'get-state  ') echo device ;;
                    'emu avd name') printf 'hibi-api36\r\nOK\r\n' ;;
                    'shell getprop ro.kernel.qemu'|'shell getprop sys.boot_completed') echo 1 ;;
                    'shell getprop ro.build.version.sdk') echo 36 ;;
                    'shell getprop ro.build.id') if [ -f '${pinnedImage.absolutePath}' ]; then echo BE2A.250530.026.F3; else echo unpinned; fi ;;
                    'shell getprop ro.build.version.incremental') echo 13894323 ;;
                    'shell getprop persist.sys.locale') echo it-IT ;;
                    'shell am instrument') exit 0 ;;
                    *) exit 2 ;;
                esac
            """.trimIndent() + "\n")
            check(setExecutable(true))
        }
        fun rejected(check: () -> Unit) = runCatching(check).exceptionOrNull()?.message.orEmpty()
        fun target(profile: WidgetAvdProfile, locale: WidgetLocale = WidgetLocale.ENGLISH) =
            WidgetDevice(adb, "emulator-5560", profile, locale)
        check("explicit emulator" in rejected {
            WidgetDevice(adb, "physical-device", WidgetAvdProfile.API_36, WidgetLocale.ENGLISH)
        })
        check(!calls.exists())
        check("expected the dedicated hibi-api37" in rejected { target(WidgetAvdProfile.API_37).preflight() })
        check(calls.readLines() == listOf("-s emulator-5560 get-state", "-s emulator-5560 emu avd name"))
        val english = target(WidgetAvdProfile.API_36)
        check("Wrong pinned Android system image" in rejected { english.preflight() })
        check(calls.readLines().all { it.startsWith("-s emulator-5560 ") })
        check(calls.readLines().last() == "-s emulator-5560 shell getprop ro.build.id")

        pinnedImage.writeText("pinned")
        check("Expected the AVD system locale en-US" in rejected { english.preflight() })
        check(calls.readLines().last() == "-s emulator-5560 shell getprop persist.sys.locale")
        check("Select en-US or it-IT" in rejected { WidgetLocale.named("fr-FR") })
        val italian = target(WidgetAvdProfile.API_36, WidgetLocale.named("it-IT"))
        // This fake stops at screen checks, so reaching wm means Italian cleared the locale gate.
        check("adb shell wm failed" in rejected { italian.preflight() })
        check(calls.readLines().last() == "-s emulator-5560 shell wm size")
        check(italian.instrument(WidgetTest("Example", "example")).exitCode == 0)
        check("-e hibiWidgetLocale it-IT -e class io.calcifer.hibi.demo.Example#example" in calls.readLines().last())
    }
}
