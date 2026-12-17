// SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
// SPDX-License-Identifier: GPL-3.0-or-later

import java.io.StringReader
import java.util.Properties

pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "Rhythm"
include(":app")
include(":native-audio")
include(":macrobenchmark")

val localPropertiesText = providers.fileContents(layout.rootDirectory.file("local.properties")).asText.orNull
val localProperties = Properties().apply {
    if (localPropertiesText != null) {
        load(StringReader(localPropertiesText))
    }
}
// Prefer the pinned submodule; allow separation.localBuildDir as a fallback for external local checkouts.
val localSeparationBuildDir = listOfNotNull(
    file("third_party/media3-causal-separation"),
    providers.gradleProperty("separation.localBuildDir").orNull?.let(::file),
    localProperties.getProperty("separation.localBuildDir")?.let(::file),
).firstOrNull { dir -> dir.resolve("settings.gradle.kts").isFile }

if (localSeparationBuildDir != null) {
    // Why mirror sdk.dir: AGP inside an included build does not inherit local.properties from the
    // host root, so fresh recursive clones without ANDROID_HOME/ANDROID_SDK_ROOT still configure.
    val hasSdkEnv = !providers.environmentVariable("ANDROID_HOME").orNull.isNullOrBlank() ||
        !providers.environmentVariable("ANDROID_SDK_ROOT").orNull.isNullOrBlank()
    val includedLocalProps = localSeparationBuildDir.resolve("local.properties")
    if (!hasSdkEnv && !includedLocalProps.isFile && localPropertiesText != null) {
        val sdkDirLine = localPropertiesText.lineSequence()
            .firstOrNull { it.trimStart().startsWith("sdk.dir=") }
        if (sdkDirLine != null) {
            includedLocalProps.writeText("$sdkDirLine\n")
        }
    }

    includeBuild(localSeparationBuildDir) {
        dependencySubstitution {
            substitute(module("io.github.wluhwluh:separation-core"))
                .using(project(":separation-core"))
            substitute(module("io.github.wluhwluh:separation-media3"))
                .using(project(":separation-media3"))
        }
    }
}
