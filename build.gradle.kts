// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

plugins {
    id("com.android.library") version "9.2.0"
    id("org.jetbrains.kotlin.android") version "2.2.10"
    `maven-publish`
}

group = "app.vauchi"
version = "0.1.0"

dependencyLocking {
    lockAllConfigurations()
    lockMode.set(LockMode.STRICT)
}

android {
    namespace = "app.vauchi.hardware"
    compileSdk = 36
    defaultConfig {
        minSdk = 26
        testApplicationId = "app.vauchi.hardware.probe"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            // CI's shared address receives Maven Central HTTP 429 (private#773).
            it.systemProperty(
                "robolectric.dependency.repo.url",
                "https://maven-central.storage-download.googleapis.com/maven2",
            )
        }
    }
    publishing {
        singleVariant("release") { withSourcesJar() }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        variant.androidTest?.sources?.assets?.addStaticSourceDirectory("src/test/resources")
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    api("app.vauchi:contract:0.103.0")
    implementation("com.google.zxing:core:3.5.4")
    implementation("androidx.core:core-ktx:1.15.0")
    api("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    api("androidx.lifecycle:lifecycle-runtime:2.8.7")
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("io.kotest:kotest-property:5.9.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation("org.ow2.asm:asm:9.10.1")
    testImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}

val verifyHardwareDependencies by tasks.registering {
    group = "verification"
    description = "Reject Compose, Core and app artifacts in production hardware variants"
    doLast {
        val forbidden = sortedSetOf<String>()
        val names = listOf("debugCompileClasspath", "debugRuntimeClasspath", "releaseCompileClasspath", "releaseRuntimeClasspath")
        for (name in names) {
            val configuration = configurations.getByName(name)
            val root = configuration.incoming.resolutionResult.rootComponent.get().id
            for (component in configuration.incoming.resolutionResult.allComponents) {
                when (val id = component.id) {
                    is org.gradle.api.artifacts.component.ModuleComponentIdentifier -> {
                        val compose = id.group.split('.').contains("compose")
                        val vauchi = id.group == "app.vauchi" || id.group.startsWith("app.vauchi.")
                        val application = vauchi && !(id.group == "app.vauchi" && id.module == "contract")
                        if (compose || application) forbidden.add("$name: ${id.displayName}")
                    }
                    is org.gradle.api.artifacts.component.ProjectComponentIdentifier -> {
                        if (id != root) forbidden.add("$name: ${id.displayName}")
                    }
                }
            }
            check(forbidden.isEmpty()) { "Forbidden hardware dependencies:\n${forbidden.joinToString("\n")}" }
            for (artifact in configuration.incoming.artifacts.artifacts) {
                if (artifact.id.componentIdentifier !is org.gradle.api.artifacts.component.ModuleComponentIdentifier) {
                    forbidden.add("$name: ${artifact.id.displayName}")
                }
            }
        }
        check(forbidden.isEmpty()) { "Forbidden hardware dependencies:\n${forbidden.joinToString("\n")}" }
        logger.lifecycle("Hardware dependency boundary checked: debug/release compile/runtime")
    }
}

tasks.named("preBuild") { dependsOn(verifyHardwareDependencies) }

val releaseVersion = version.toString()
val releaseTag = providers.environmentVariable("CI_COMMIT_TAG").orElse("").get()
val releaseProject = providers.environmentVariable("CI_PROJECT_PATH").orElse("").get()
val releaseProjectId = providers.environmentVariable("CI_PROJECT_ID").orElse("").get()
val releaseTokenPresent = providers.environmentVariable("CI_JOB_TOKEN").orElse("").get().isNotBlank()

val verifyMavenRelease by tasks.registering {
    inputs.properties(mapOf(
        "version" to releaseVersion,
        "tag" to releaseTag,
        "project" to releaseProject,
        "projectId" to releaseProjectId,
        "tokenPresent" to releaseTokenPresent,
    ))
    doLast {
        require(releaseVersion.matches(Regex("""(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)"""))) {
            "Maven releases require a stable semantic version"
        }
        require(releaseTag == "v$releaseVersion") { "Release tag must match v$releaseVersion" }
        require(releaseProject == "vauchi/android-hw") { "Publish only from vauchi/android-hw" }
        require(releaseProjectId.matches(Regex("[1-9][0-9]*"))) { "A GitLab project ID is required" }
        require(releaseTokenPresent) { "A CI job token is required" }
    }
}

publishing {
    repositories {
        maven {
            name = "Local"
            url = file(providers.gradleProperty("vauchiPublicationDir").orElse(
                layout.buildDirectory.dir("maven-repository").map { it.asFile.absolutePath },
            ).get()).toURI()
        }
        maven {
            name = "GitLab"
            url = uri("https://gitlab.com/api/v4/projects/${releaseProjectId.ifEmpty { "0" }}/packages/maven")
            credentials(HttpHeaderCredentials::class) {
                name = "Job-Token"
                value = providers.environmentVariable("CI_JOB_TOKEN").orNull
            }
            authentication { create<HttpHeaderAuthentication>("header") }
        }
    }
    publications {
        register<MavenPublication>("release") {
            artifactId = "android-hw"
            pom {
                name.set("Vauchi Android hardware")
                description.set("Android hardware adapters for Vauchi's command/event contract")
                url.set("https://gitlab.com/vauchi/android-hw")
                licenses {
                    license {
                        name.set("GPL-3.0-or-later")
                        url.set("https://www.gnu.org/licenses/gpl-3.0.html")
                    }
                }
                scm {
                    connection.set("scm:git:https://gitlab.com/vauchi/android-hw.git")
                    url.set("https://gitlab.com/vauchi/android-hw")
                }
            }
            afterEvaluate { from(components["release"]) }
        }
    }
}

tasks.withType<PublishToMavenRepository>().configureEach {
    if (name.endsWith("ToGitLabRepository")) dependsOn(verifyMavenRelease)
}
