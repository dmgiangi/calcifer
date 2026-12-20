import com.android.build.api.artifact.SingleArtifact
import io.calcifer.hibi.build.CapturePlayStoreScreenshots
import io.calcifer.hibi.build.HibiIntegrationService
import io.calcifer.hibi.build.RetainWidgetUpdateApkTask
import io.calcifer.hibi.build.VerifyHibiGoogleIntegration
import io.calcifer.hibi.build.VerifyHibiIntegration
import io.calcifer.hibi.build.WidgetCheckMode
import io.calcifer.hibi.build.WidgetVerificationTask
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import javax.inject.Inject

plugins {
    id("com.android.application") version "9.5.3"
    // Match Kotlin built into AGP 9.2.
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10"
    id("io.calcifer.hibi.verification")
}

val hibiReleaseApi = "https://api.hibi.calcifer.tech"
val hibiGoogleClientId = providers.gradleProperty("hibiGoogleClientId").getOrElse("").also { id ->
    require(id.isEmpty() || id.matches(Regex("[a-zA-Z0-9-]+\\.apps\\.googleusercontent\\.com"))) {
        "hibiGoogleClientId must be the public Google Web client ID."
    }
}

val hibiBuildToolsVersion = "36.0.0"

android {
    namespace = "io.calcifer.hibi.demo"
    compileSdk = 37
    buildToolsVersion = hibiBuildToolsVersion

    defaultConfig {
        applicationId = "io.calcifer.hibi"
        minSdk = 36
        targetSdk = 37
        versionCode = providers.gradleProperty("hibiVersionCode").map(String::toInt).getOrElse(1)
        versionName = "0.1.$versionCode"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "HIBI_API", "\"\"")
    }

    buildTypes {
        create("integration") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".fixture"
            matchingFallbacks += "debug"
            buildConfigField("String", "HIBI_ISSUER", "\"https://localhost:18443\"")
            buildConfigField("String", "HIBI_API", "\"https://localhost:18443\"")
            buildConfigField("String", "HIBI_CALLBACK", "\"io.calcifer.hibi.fixture:/oauth2/callback\"")
        }
        create("design") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".design"
            matchingFallbacks += "debug"
            buildConfigField("String", "HIBI_ISSUER", "\"\"")
            buildConfigField("String", "HIBI_CALLBACK", "\"\"")
        }
        named("release") {
            isDebuggable = false
            buildConfigField("String", "HIBI_API", "\"$hibiReleaseApi\"")
            buildConfigField("String", "HIBI_GOOGLE_CLIENT_ID", "\"$hibiGoogleClientId\"")
        }
    }
    sourceSets {
        named("design") { kotlin.directories.add("src/legacy/java") }
        named("integration") { kotlin.directories.add("src/legacy/java") }
    }
    testBuildType = providers.gradleProperty("hibiTestBuildType").getOrElse("integration").also {
        require(it == "integration" || it == "design") { "hibiTestBuildType must be integration or design" }
    }

    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Kotlin 2.2 checks all modules on the classpath. Google ID 1.2.1 publishes 2.4 metadata;
// the release adapter uses its Java ABI only. Keep the exception off fixture and test compiles.
tasks.withType<KotlinCompile>().matching { it.name == "compileReleaseKotlin" }.configureEach {
    compilerOptions.freeCompilerArgs.add("-Xskip-metadata-version-check")
}

@CacheableTask
abstract class PackageHibiCatalogs : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val english: RegularFileProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val italian: RegularFileProperty
    @get:OutputDirectory abstract val output: DirectoryProperty

    @TaskAction
    fun copySnapshots() {
        val assets = output.get().asFile.resolve("hibi-localization")
        english.get().asFile.copyTo(assets.resolve("en.json"), overwrite = true)
        italian.get().asFile.copyTo(assets.resolve("it.json"), overwrite = true)
    }
}

androidComponents.onVariants { variant ->
    val catalogs = rootProject.layout.projectDirectory.dir("../localization")
    val packageCatalogs = tasks.register<PackageHibiCatalogs>("package${variant.name.replaceFirstChar(Char::uppercaseChar)}HibiCatalogs") {
        english.set(catalogs.file("en.json"))
        italian.set(catalogs.file("it.json"))
    }
    checkNotNull(variant.sources.assets).addGeneratedSourceDirectory(packageCatalogs, PackageHibiCatalogs::output)
}

// Keep AGP's debug build type as a template, but do not produce a debug APK.
androidComponents.beforeVariants(androidComponents.selector().withBuildType("debug")) {
    it.enable = false
}

@DisableCachingByDefault(because = "Release signing depends on credentials supplied by the operator")
abstract class SignHibiRelease @Inject constructor(private val execOperations: ExecOperations) : DefaultTask() {
    @get:Input abstract val googleClientConfigured: Property<Boolean>
    @get:Input abstract val expectedVersionCode: Property<Int>
    @get:Optional @get:InputDirectory abstract val unsignedApks: DirectoryProperty
    @get:Optional @get:InputFile abstract val prebuiltApk: RegularFileProperty
    @get:InputFile abstract val apkSignerJar: RegularFileProperty
    @get:InputFile abstract val aaptExecutable: RegularFileProperty
    @get:OutputFile abstract val signedApk: RegularFileProperty

    init {
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun sign() {
        check(prebuiltApk.isPresent || googleClientConfigured.get()) {
            "Set hibiGoogleClientId to the public Google Web client ID for a signed release."
        }
        fun input(name: String): String = System.getenv(name)?.takeIf { it.isNotBlank() }
            ?: error("Missing release signing input: $name")

        val keystore = File(input("HIBI_RELEASE_KEYSTORE"))
        check(keystore.isAbsolute && keystore.isFile) { "HIBI_RELEASE_KEYSTORE must point to an existing absolute path." }
        val alias = input("HIBI_RELEASE_KEY_ALIAS")
        input("HIBI_RELEASE_STORE_PASSWORD")
        input("HIBI_RELEASE_KEY_PASSWORD")
        val expected = input("HIBI_RELEASE_CERT_SHA256").replace(":", "").lowercase()
        check(expected.matches(Regex("[0-9a-f]{64}"))) { "HIBI_RELEASE_CERT_SHA256 must be a SHA-256 certificate fingerprint." }
        val unsigned = prebuiltApk.orNull?.asFile ?: unsignedApks.get().asFile.listFiles()
            ?.singleOrNull { it.isFile && it.name.endsWith("-unsigned.apk") }
            ?: error("Expected exactly one unsigned release APK.")
        val output = signedApk.get().asFile.toPath()
        Files.createDirectories(output.parent)
        val temporary = Files.createTempFile(output.parent, "hibi-release-", ".apk")

        fun runTool(step: String, vararg command: Any): String {
            val stdout = ByteArrayOutputStream()
            val result = execOperations.exec {
                commandLine(*command)
                standardOutput = stdout
                errorOutput = ByteArrayOutputStream()
                isIgnoreExitValue = true
            }
            check(result.exitValue == 0) { "APK $step failed; check the release signing inputs and Android SDK build tools." }
            return stdout.toString(Charsets.UTF_8.name())
        }

        fun apkSigner(vararg args: String): String = runTool(args.first(),
            File(System.getProperty("java.home"), "bin/java"), "-jar", apkSignerJar.get().asFile, *args)

        try {
            apkSigner("sign", "--ks", keystore.path, "--ks-key-alias", alias,
                "--ks-pass", "env:HIBI_RELEASE_STORE_PASSWORD", "--key-pass", "env:HIBI_RELEASE_KEY_PASSWORD",
                "--v4-signing-enabled", "false", "--out", temporary.toString(), unsigned.path)
            val fingerprint = Regex("(?m)^Signer #\\d+ certificate SHA-256 digest: ([0-9a-fA-F]+)\\s*$")
            val actual = fingerprint.findAll(apkSigner("verify", "--print-certs", temporary.toString()))
                .map { it.groupValues[1].lowercase() }.toList()
            check(actual == listOf(expected)) { "Release signer does not match the configured owner certificate fingerprint." }
            val metadata = runTool("metadata inspection", aaptExecutable.get().asFile, "dump", "badging", temporary.toString())
            val owner = "package: name='tech.calcifer.hibi' versionCode='${expectedVersionCode.get()}' "
            check(metadata.lineSequence().any { it.startsWith(owner) } &&
                metadata.lineSequence().none { it.trim() == "application-debuggable" }) {
                "Signed release must be non-debuggable and match the owner application ID and requested version code."
            }
            check(metadata.lineSequence().any { it.startsWith("launchable-activity: name='io.calcifer.hibi.demo.MainActivity' ") }) {
                "Signed release must expose MainActivity in the launcher."
            }
            // AAPT may shorten resource paths in release builds; inspect the declared icon.
            val iconPath = Regex("""(?m)^application: label='Hibi' icon='(res/[^'\r\n]+\.xml)'$""")
                .find(metadata)?.groupValues?.get(1) ?: error("Signed release has no Hibi launcher icon.")
            val icon = runTool("launcher icon inspection", aaptExecutable.get().asFile,
                "dump", "xmltree", temporary.toString(), iconPath)
            check(listOf("adaptive-icon", "background", "foreground", "monochrome").all { layer ->
                icon.lineSequence().any { it.trimStart().startsWith("E: $layer (") }
            }) { "Signed release must have an adaptive launcher icon with a monochrome layer." }
            Files.move(temporary, output, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}

androidComponents.onVariants(androidComponents.selector().withBuildType("release")) { variant ->
    // Credential Manager uses this ID; keep the fixture and design IDs unchanged.
    variant.applicationId.set("tech.calcifer.hibi")
    tasks.register<SignHibiRelease>("assembleSignedRelease") {
        group = "build"
        description = "Build and verify a release APK with the operator's signing identity."
        googleClientConfigured.set(hibiGoogleClientId.isNotEmpty())
        expectedVersionCode.set(variant.outputs.single().versionCode)
        val downloadedApk = providers.gradleProperty("hibiUnsignedApk").orNull
        if (downloadedApk == null) {
            unsignedApks.set(variant.artifacts.get(SingleArtifact.APK))
        } else {
            prebuiltApk.set(rootProject.file(downloadedApk))
        }
        val sdk = androidComponents.sdkComponents.sdkDirectory
        apkSignerJar.set(sdk.map { it.file("build-tools/$hibiBuildToolsVersion/lib/apksigner.jar") })
        aaptExecutable.set(sdk.map { it.file("build-tools/$hibiBuildToolsVersion/aapt") })
        signedApk.set(layout.buildDirectory.file("outputs/apk/signed-release/hibi-release.apk"))
    }
}

@CacheableTask
abstract class PackageHibiShoppingContract @Inject constructor(private val execOperations: ExecOperations) : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val openApi: RegularFileProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val examples: RegularFileProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val validator: RegularFileProperty
    @get:OutputDirectory abstract val output: DirectoryProperty

    @TaskAction
    fun verifyAndCopy() {
        execOperations.exec { commandLine("python3", validator.get().asFile) }
        val assets = output.get().asFile.resolve("hibi-contracts")
        openApi.get().asFile.copyTo(assets.resolve("openapi.yaml"), overwrite = true)
        examples.get().asFile.copyTo(assets.resolve("shopping-examples.json"), overwrite = true)
    }
}

// Both supported test build types compile the same androidTest sources. Never attach these to the app APK.
androidComponents.onVariants { variant ->
    val instrumentation = variant.androidTest ?: return@onVariants
    val contracts = rootProject.layout.projectDirectory.dir("../contracts")
    val packageContract = tasks.register<PackageHibiShoppingContract>("package${variant.name.replaceFirstChar(Char::uppercaseChar)}ShoppingContractForAndroidTest") {
        openApi.set(contracts.file("openapi.yaml"))
        examples.set(contracts.file("shopping-examples.json"))
        validator.set(contracts.file("validate.py"))
    }
    checkNotNull(instrumentation.sources.assets).addGeneratedSourceDirectory(packageContract, PackageHibiShoppingContract::output)
}

androidComponents.onVariants(androidComponents.selector().withBuildType("integration")) { variant ->
    val sdk = androidComponents.sdkComponents.sdkDirectory
    val appApkFile = variant.artifacts.get(SingleArtifact.APK).map { it.file("app-integration.apk") }
    val aapt = sdk.map { it.file("build-tools/$hibiBuildToolsVersion/aapt") }
    val apksigner = sdk.map { it.file("build-tools/$hibiBuildToolsVersion/apksigner") }
    val retained = layout.buildDirectory.file("hibi-widget-update/previous.apk")
    tasks.register<RetainWidgetUpdateApkTask>("retainWidgetUpdateApk") {
        group = "verification"
        description = "Retain the current integration APK as the first version for the widget update check."
        appApk.set(appApkFile)
        aaptExecutable.set(aapt)
        apksignerExecutable.set(apksigner)
        retainedApk.set(retained)
    }
    val instrumentation = variant.androidTest ?: return@onVariants
    val testApkFile = instrumentation.artifacts.get(SingleArtifact.APK).map { it.file("app-integration-androidTest.apk") }
    val adb = sdk.map { it.file("platform-tools/adb") }
    tasks.register<CapturePlayStoreScreenshots>("capturePlayStoreScreenshots") {
        group = "verification"
        description = "Stage bilingual Play Store screenshots from the offline Hibi fixture."
        serial.set(providers.gradleProperty("hibiEmulatorSerial").orElse(""))
        avdName.set(providers.gradleProperty("hibiAvdProfile").orElse(""))
        adbExecutable.set(adb)
        aaptExecutable.set(aapt)
        apksignerExecutable.set(apksigner)
        appApk.set(appApkFile)
        testApk.set(testApkFile)
        candidates.set(layout.buildDirectory.dir("outputs/play-store-screenshots"))
    }
    val service = gradle.sharedServices.registerIfAbsent("hibiIntegration", HibiIntegrationService::class.java) {
        maxParallelUsages.set(1)
    }
    tasks.register<VerifyHibiIntegration>("verifyIntegration") {
        group = "verification"
        description = "Verify the offline Shopping contract and real disposable services on explicitly selected AVDs."
        adbExecutable.set(adb)
        integrationApk.set(appApkFile)
        instrumentationApk.set(testApkFile)
        repositoryRoot.set(rootProject.layout.projectDirectory.dir("../../.."))
        reportDirectory.set(layout.buildDirectory.dir("reports/hibi-integration"))
        serials.set(providers.gradleProperty("hibiIntegrationSerials").map { it.split(',').map(String::trim) }.orElse(emptyList()))
        consentOnly.set(providers.gradleProperty("hibiIntegrationConsentOnly").map(String::toBooleanStrict).orElse(false))
        integrationService.set(service)
        usesService(service)
    }
    tasks.register<VerifyHibiGoogleIntegration>("verifyGoogleIntegration") {
        group = "verification"
        description = "Verify Hibi sessions with synthetic Google assertions on disposable Android emulators."
        adbExecutable.set(adb)
        integrationApk.set(appApkFile)
        instrumentationApk.set(testApkFile)
        repositoryRoot.set(rootProject.layout.projectDirectory.dir("../../.."))
        reportDirectory.set(layout.buildDirectory.dir("reports/hibi-google-integration"))
        serials.set(providers.gradleProperty("hibiIntegrationSerials").map { it.split(',').map(String::trim) }.orElse(emptyList()))
    }
    for ((name, checkMode) in listOf(
        "verifyWidget" to WidgetCheckMode.VERIFY,
        "captureWidgetReferences" to WidgetCheckMode.CAPTURE,
        "verifyWidgetUpdate" to WidgetCheckMode.UPDATE,
    )) {
        tasks.register<WidgetVerificationTask>(name) {
            group = "verification"
            description = "Run the offline Hibi widget ${checkMode.name.lowercase()} workflow on a dedicated AVD."
            mode.set(checkMode)
            serial.set(providers.gradleProperty("hibiEmulatorSerial"))
            avdName.set(providers.gradleProperty("hibiAvdProfile"))
            adbExecutable.set(adb)
            aaptExecutable.set(aapt)
            apksignerExecutable.set(apksigner)
            appApk.set(appApkFile)
            testApk.set(testApkFile)
            reportDirectory.set(layout.buildDirectory.dir("reports/hibi-widget/${checkMode.name.lowercase()}"))
            if (checkMode == WidgetCheckMode.VERIFY) {
                referenceDirectory.set(rootProject.layout.projectDirectory.dir("build-logic/src/test/resources/widget-references"))
            }
            if (checkMode == WidgetCheckMode.UPDATE) previousApk.set(retained)
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.02.01")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.glance:glance-appwidget:1.1.1")

    releaseImplementation("androidx.credentials:credentials:1.6.0")
    releaseImplementation("androidx.credentials:credentials-play-services-auth:1.6.0")
    releaseImplementation("com.google.android.libraries.identity.googleid:googleid:1.2.1")

    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    // Older Espresso versions reflect into an InputManager method unavailable on API 37.
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
}
