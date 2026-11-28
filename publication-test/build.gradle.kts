// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

dependencyLocking {
    lockAllConfigurations()
    lockMode.set(LockMode.STRICT)
}

android {
    namespace = "app.vauchi.publicationtest"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    implementation("app.vauchi:android-hw:0.1.0")
}

val publishedRuntime = configurations.matching { it.name == "debugRuntimeClasspath" }
tasks.register("verifyPublishedDependencies") {
    doLast {
        val runtime = publishedRuntime.single()
        val resolved = runtime.incoming.resolutionResult
        val modules = resolved.allComponents.mapNotNull {
            it.id as? org.gradle.api.artifacts.component.ModuleComponentIdentifier
        }
        check(modules.filter { it.group == "app.vauchi" && it.module == "contract" }
            .map { it.version } == listOf("0.103.0")) { "Expected exactly contract 0.103.0" }
        check(modules.filter { it.group == "app.vauchi" && it.module == "android-hw" }
            .map { it.version } == listOf("0.1.0")) { "Expected the published hardware 0.1.0" }
        check(modules.none { it.group == "app.vauchi" && it.module == "vauchi-platform" }) {
            "The hardware consumer must not pull Core"
        }
        check(resolved.allDependencies.filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>()
            .none { it.selected.id is org.gradle.api.artifacts.component.ProjectComponentIdentifier }) {
            "Publication verification must not substitute a project dependency"
        }
        runtime.incoming.artifacts.artifactFiles.files
    }
}
