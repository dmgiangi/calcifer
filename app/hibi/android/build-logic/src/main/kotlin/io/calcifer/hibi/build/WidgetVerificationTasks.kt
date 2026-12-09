package io.calcifer.hibi.build

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.options.Option
import org.gradle.work.DisableCachingByDefault

/** Capture stages candidates for review; only verify compares against approved references. */
enum class WidgetCheckMode { VERIFY, CAPTURE, UPDATE }

@DisableCachingByDefault(because = "Runs offline instrumentation on a selected disposable emulator")
abstract class WidgetVerificationTask : DefaultTask() {
    @get:Input abstract val mode: Property<WidgetCheckMode>
    @get:Input abstract val serial: Property<String>
    @get:Input abstract val avdName: Property<String>
    @get:Input abstract val widgetLocale: Property<String>
    @get:InputFile abstract val adbExecutable: RegularFileProperty
    @get:InputFile abstract val aaptExecutable: RegularFileProperty
    @get:InputFile abstract val apksignerExecutable: RegularFileProperty
    @get:InputFile abstract val appApk: RegularFileProperty
    @get:InputFile abstract val testApk: RegularFileProperty
    @get:InputFile @get:Optional abstract val previousApk: RegularFileProperty
    @get:InputDirectory @get:Optional abstract val referenceDirectory: DirectoryProperty
    @get:OutputDirectory abstract val reportDirectory: DirectoryProperty

    init {
        outputs.upToDateWhen { false }
        widgetLocale.convention(WidgetLocale.ENGLISH.tag)
    }

    @Option(option = "widget-locale", description = "Require this AVD system locale (en-US or it-IT); Italian is verify-only.")
    fun chooseWidgetLocale(tag: String) {
        widgetLocale.set(tag)
    }

    @TaskAction
    fun verifyWidget() {
        try {
            val checkMode = mode.get()
            val locale = WidgetLocale.named(widgetLocale.get())
            check(checkMode == WidgetCheckMode.VERIFY || locale == WidgetLocale.ENGLISH) {
                "Widget reference capture and APK update checks require en-US"
            }
            val profile = WidgetAvdProfile.named(avdName.get())
            val references = referenceDirectory.asFile.orNull
            val olderApk = previousApk.asFile.orNull
            check((checkMode == WidgetCheckMode.VERIFY) == (references != null)) {
                "Set referenceDirectory only for widget VERIFY mode"
            }
            check((checkMode == WidgetCheckMode.UPDATE) == (olderApk != null)) {
                "Set previousApk only for widget UPDATE mode"
            }
            val profileReferences = references?.takeIf { locale == WidgetLocale.ENGLISH }?.resolve(profile.avdName)
            profileReferences?.let { directory ->
                val missing = listOf("app.png", "widget.png").filterNot { directory.resolve(it).isFile }
                check(missing.isEmpty()) {
                    "Missing reviewed references for ${profile.avdName}: ${missing.joinToString()}; run explicit capture to stage candidates"
                }
            }
            val currentApk = appApk.get().asFile
            val instrumentationApk = testApk.get().asFile
            val tools = WidgetApkTools(aaptExecutable.get().asFile, apksignerExecutable.get().asFile)
            val current = tools.app(currentApk)
            tools.checkTest(instrumentationApk, current.certificate)
            val older = olderApk?.let {
                check(!Files.isSameFile(it.toPath(), currentApk.toPath())) {
                    "Widget update requires separate retained and current APK files"
                }
                tools.app(it).also { previous ->
                    check(previous.versionCode < current.versionCode) { "Widget update requires a higher version code" }
                    check(previous.certificate == current.certificate) { "Widget update requires the same debug signer" }
                }
            }
            val device = WidgetDevice(adbExecutable.get().asFile, serial.get(), profile, locale)
            takeHostLock().use {
                device.preflight()
                val root = reportDirectory.dir(profile.avdName).get().asFile.apply { mkdirs() }
                val report = Files.createTempDirectory(root.toPath(), "${checkMode.name.lowercase()}-${locale.tag}-").toFile()
                logger.lifecycle("Widget evidence ({} {}): {}", profile.avdName, locale.tag, report)
                val run = WidgetRun(device, report) { logger.lifecycle("{} {} {}", profile.avdName, locale.tag, it) }
                run.writeProfile()
                device.withInstalledWidgetApps {
                    device.prepareOffline()
                    if (olderApk != null && older != null) {
                        run.update(olderApk, older, currentApk, current, instrumentationApk)
                    } else {
                        device.installFresh(currentApk, current, instrumentationApk)
                        run.checkSurfaces(profileReferences)
                    }
                }
            }
        } catch (failure: IllegalStateException) {
            throw GradleException(failure.message ?: "Widget verification failed", failure)
        }
    }
}

@DisableCachingByDefault(because = "Explicitly retains a verified local integration build for an update check")
abstract class RetainWidgetUpdateApkTask : DefaultTask() {
    @get:InputFile abstract val aaptExecutable: RegularFileProperty
    @get:InputFile abstract val apksignerExecutable: RegularFileProperty
    @get:InputFile abstract val appApk: RegularFileProperty
    @get:OutputFile abstract val retainedApk: RegularFileProperty

    @TaskAction
    fun retain() {
        val source = appApk.get().asFile
        val target = retainedApk.get().asFile.canonicalFile
        check(target != source.canonicalFile && (!target.exists() || !Files.isSameFile(source.toPath(), target.toPath()))) {
            "Retain the APK at a different path from the current Gradle build output"
        }
        target.parentFile.mkdirs()
        val staged = Files.createTempFile(target.parentFile.toPath(), ".widget-apk-", ".apk")
        try {
            source.copyTo(staged.toFile(), overwrite = true)
            val metadata = WidgetApkTools(aaptExecutable.get().asFile, apksignerExecutable.get().asFile).app(staged.toFile())
            Files.move(staged, target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            logger.lifecycle("Retained Hibi integration APK version {} at {}", metadata.versionCode, target)
        } finally {
            Files.deleteIfExists(staged)
        }
    }
}
