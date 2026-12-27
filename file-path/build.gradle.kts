import com.ditchoom.conventions.LayerGroup
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    signing
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Vocabulary) {
    // What a text that is no path is answered with.
    mayUse(":outcome")
}

// :file-path (com.ditchoom:file-path, package com.ditchoom.file.path): FilePath, the one way a file is named, and why a text is none. No file
// system: the modules below :file (the root module, :trace, :quic) take and give paths and open files by their own means. :file has it as
// `api`. Common code only.

val appleTargets =
    org.jetbrains.kotlin.konan.target.HostManager.hostIsMac &&
        providers.gradleProperty("appleTargets").map(String::toBooleanStrict).getOrElse(true)
val linuxTargets =
    org.jetbrains.kotlin.konan.target.HostManager.hostIsLinux &&
        providers.gradleProperty("linuxTargets").map(String::toBooleanStrict).getOrElse(true)
val isMainBranchGithub = System.getenv("GITHUB_REF") == "refs/heads/main"

repositories {
    google {
        content {
            includeGroupAndSubgroups("androidx")
            includeGroupAndSubgroups("com.android")
            includeGroupAndSubgroups("com.google")
        }
    }
    mavenCentral()
}

kotlin {
    jvmToolchain(21)
    explicitApi()

    androidTarget {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        publishLibraryVariants("release")
    }
    jvm {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }
    js {
        browser()
        nodejs {
            testTask {
                useMocha {
                    timeout = "30s"
                }
            }
        }
    }
    wasmJs {
        browser()
        nodejs()
    }

    if (appleTargets) {
        macosArm64()
        iosArm64()
        iosSimulatorArm64()
        tvosArm64()
        tvosSimulatorArm64()
        watchosDeviceArm64()
        watchosSimulatorArm64()
    }

    if (linuxTargets) {
        linuxX64()
        linuxArm64()
    }

    // Return-value checker: Full on main (every function's result counts), Check on tests (annotated ones only).
    targets.configureEach {
        compilations.configureEach {
            val mode = if (name.contains("test", ignoreCase = true)) "check" else "full"
            compileTaskProvider.configure { compilerOptions.freeCompilerArgs.add("-Xreturn-value-checker=$mode") }
        }
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        commonMain.dependencies {
            api(project(":outcome"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

android {
    compileSdk = 37
    (this as com.android.build.api.dsl.LibraryExtension)
        .sourceSets
        .getByName("main")
        .manifest
        .srcFile("src/androidMain/AndroidManifest.xml")
    (this as com.android.build.api.dsl.LibraryExtension)
        .sourceSets
        .getByName("main")
        .baselineProfiles
        .srcDir("src/androidMain/baselineProfiles")
    defaultConfig {
        minSdk = 28
    }
    namespace = "com.ditchoom.file.path"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
            withJavadocJar()
        }
    }
}

// --- Publishing --- (coordinates from address/gradle.properties; signing as for the sibling modules)

val publishedGroupId: String by project
val libraryName: String by project
val artifactName: String by project
val libraryDescription: String by project
val siteUrl: String by project
val gitUrl: String by project
val licenseName: String by project
val licenseUrl: String by project
val developerOrg: String by project
val developerName: String by project
val developerEmail: String by project
val developerId: String by project

project.group = publishedGroupId
project.version = rootProject.version

val signingInMemoryKey = project.findProperty("signingInMemoryKey")
val signingInMemoryKeyPassword = project.findProperty("signingInMemoryKeyPassword")
val shouldSignAndPublish = isMainBranchGithub && signingInMemoryKey is String && signingInMemoryKeyPassword is String

if (shouldSignAndPublish) {
    signing {
        useInMemoryPgpKeys(signingInMemoryKey as String, signingInMemoryKeyPassword as String)
        sign(publishing.publications)
    }
}

mavenPublishing {
    if (shouldSignAndPublish) {
        publishToMavenCentral()
        signAllPublications()
    }

    coordinates(publishedGroupId, artifactName, project.version.toString())

    pom {
        name.set(libraryName)
        description.set(libraryDescription)
        url.set(siteUrl)
        licenses {
            license {
                name.set(licenseName)
                url.set(licenseUrl)
            }
        }
        developers {
            developer {
                id.set(developerId)
                name.set(developerName)
                email.set(developerEmail)
            }
        }
        organization {
            name.set(developerOrg)
        }
        scm {
            connection.set(gitUrl)
            developerConnection.set(gitUrl)
            url.set(siteUrl)
        }
    }
}

ktlint {
    verbose.set(true)
    outputToConsole.set(true)
    android.set(true)
    filter {
        exclude("**/generated/**")
        exclude("**/build/**")
    }
}
