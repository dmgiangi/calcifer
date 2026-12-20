plugins {
    `java-gradle-plugin`
    id("org.jetbrains.kotlin.jvm") version "2.2.10"
}

group = "io.calcifer.hibi"

repositories {
    google()
    mavenCentral()
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin.compilerOptions {
    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    // Use only the Java Gradle API; the wrapper also puts its newer Kotlin metadata on gradleApi().
    freeCompilerArgs.add("-Xskip-metadata-version-check")
}

val hostChecks = listOf("HibiIntegrationSelfTest", "WidgetVerificationHostTest", "PlayStoreCaptureHostTest").map { test ->
    tasks.register<JavaExec>("run$test") {
        classpath = sourceSets.test.get().runtimeClasspath
        mainClass.set("io.calcifer.hibi.build.$test")
    }
}
tasks.test {
    // The host self-tests are dependency-free JVM entry points, not framework-discovered tests.
    failOnNoDiscoveredTests = false
    dependsOn(hostChecks)
}

gradlePlugin {
    plugins.create("hibiVerification") {
        id = "io.calcifer.hibi.verification"
        implementationClass = "io.calcifer.hibi.build.HibiVerificationPlugin"
    }
}
