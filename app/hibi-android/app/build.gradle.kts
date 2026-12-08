plugins {
    id("com.android.application") version "9.5.3"
    // Match Kotlin built into AGP 9.2.
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10"
}

fun httpsOrigin(property: String): String = providers.gradleProperty(property).orNull?.also { origin ->
    require(origin.matches(Regex("https://[a-zA-Z0-9.-]+(:[0-9]+)?"))) { "$property must be an HTTPS origin" }
} ?: ""

android {
    namespace = "io.calcifer.hibi.demo"
    compileSdk = 37
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "io.calcifer.hibi.demo"
        minSdk = 36
        targetSdk = 37
        versionCode = providers.gradleProperty("hibiVersionCode").map(String::toInt).getOrElse(1)
        versionName = "0.1.$versionCode"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "HIBI_ISSUER", "\"\"")
        buildConfigField("String", "HIBI_API", "\"\"")
        buildConfigField("String", "HIBI_CALLBACK", "\"\"")
    }

    buildTypes {
        create("fixture") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".fixture"
            matchingFallbacks += "debug"
            buildConfigField("String", "HIBI_ISSUER", "\"https://localhost:18443\"")
            buildConfigField("String", "HIBI_API", "\"https://localhost:18443\"")
            buildConfigField("String", "HIBI_CALLBACK", "\"io.calcifer.hibi.fixture:/oauth2/callback\"")
        }
        create("design") {
            initWith(getByName("fixture"))
            applicationIdSuffix = ".design"
            manifestPlaceholders["hibiDesignScheme"] = "io.calcifer.hibi.design"
            buildConfigField("String", "HIBI_CALLBACK", "\"${manifestPlaceholders["hibiDesignScheme"]}:/oauth2/callback\"")
        }
        create("phoneTest") {
            initWith(getByName("debug"))
            // The signed owner APK retains a Keystore-backed refresh credential.
            isDebuggable = false
            applicationIdSuffix = ".phone"
            matchingFallbacks += "debug"
            val link = httpsOrigin("hibiLinkOrigin")
            manifestPlaceholders["hibiLinkHost"] = link.removePrefix("https://").also {
                require(':' !in it) { "App Links must use the default HTTPS port" }
            }.ifEmpty { "unconfigured.invalid" }
            buildConfigField("String", "HIBI_ISSUER", "\"${httpsOrigin("hibiIssuer")}\"")
            buildConfigField("String", "HIBI_API", "\"${httpsOrigin("hibiApi")}\"")
            buildConfigField("String", "HIBI_CALLBACK", if (link.isEmpty()) "\"\"" else "\"$link/oauth2/callback\"")
        }
    }
    testBuildType = providers.gradleProperty("hibiTestBuildType").getOrElse("debug")

    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.02.01")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.glance:glance-appwidget:1.1.1")

    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    // Older Espresso versions reflect into an InputManager method unavailable on API 37.
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
}
