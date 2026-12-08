package io.calcifer.hibi.build

import org.gradle.api.Plugin
import org.gradle.api.Project

class HibiVerificationPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        project.tasks.register("checkHibiBuildLogic") { task ->
            task.group = "verification"
            task.description = "Run JVM tests for the Android verification tooling."
            task.dependsOn(project.gradle.includedBuild("hibi-build-logic").task(":check"))
        }
    }
}
