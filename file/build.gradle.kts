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

layer(LayerGroup.Engines) {
    // Linux only: what the page cache does not hold is read on the ring the process's sockets are on.
    mayUse(":io-loop")
}

// :file (com.ditchoom:file, package com.ditchoom.file): files as a sibling of transport, on the shared I/O layer. The contract only
// (F4 of the files-on-the-loop design): FilePosition, FileSystem and the typed handles ReadScope / WriteScope / AppendScope, the
// FileReader / FileWriter byte adapters, the file ByteLink, Durability and FileFailure. A file is a ByteIn / ByteOut / ByteLink, so every
// verb, `copy` and every sans-io machine works on one unchanged. There is no engine here yet: `FileSystem.System` does not exist until
// the platform engines (F5, F6) land, rather than exist and throw; the in-memory FakeFileSystem is in :io-testkit.
// Everything public is @ExperimentalIoApi.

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
    jvmToolchain(25)

    // Every Outcome a link answers is one a caller must read.
    compilerOptions {
        freeCompilerArgs.add("-Xreturn-value-checker=check")
    }

    androidTarget {
        publishLibraryVariants("release")
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }
    jvm {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        // The battery of a Mac or a Windows machine by foreign calls, under META-INF/versions/21; the base class does not know it.
        compilations.create("java21") {
            compilerOptions.configure { jvmTarget.set(JvmTarget.JVM_21) }
            defaultSourceSet { kotlin.srcDir("src/jvm21Main/kotlin") }
        }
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

    // writev(2): the one call the native engine needs that platform.posix does not carry.
    targets.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>().configureEach {
        compilations.getByName("main").cinterops.create("FileGather") {
            defFile(project.file("src/nativeInterop/cinterop/FileGather.def"))
        }
    }

    // The power sources of a Mac: Kotlin's own IOKit bindings leave them out.
    if (appleTargets) {
        macosArm64().compilations.getByName("main").cinterops.create("MacPower") {
            defFile(project.file("src/nativeInterop/cinterop/MacPower.def"))
        }
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        all {
            languageSettings.optIn("kotlin.concurrent.atomics.ExperimentalAtomicApi")
            languageSettings.optIn("com.ditchoom.io.ExperimentalIoApi")
            languageSettings.optIn("com.ditchoom.io.InternalIoApi")
            languageSettings.optIn("com.ditchoom.sansio.EngineApi")
        }
        commonMain.dependencies {
            api(project(":io"))
            // FilePath, which modules below this one name files with too.
            api(project(":file-path"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            // FakeFileSystem, the FileContract kit and the byte-link fixtures.
            implementation(project(":io-testkit"))
            // The samples drive a session over a file link.
            implementation(project(":sans-io-testkit"))
        }
        // JVM and Android share one source set; the default hierarchy template has no such intermediate.
        val commonJvmMain by creating {
            dependsOn(commonMain.get())
        }
        // A read the page cache cannot answer goes through the ring the process's sockets are on.
        if (linuxTargets) named("linuxMain") { dependencies { implementation(project(":io-loop")) } }
        jvmMain.get().dependsOn(commonJvmMain)
        androidMain.get().dependsOn(commonJvmMain)
        // FileInitializer gets the application's Context, which the battery is asked through.
        androidMain.dependencies { implementation(libs.androidx.startup.runtime) }
    }
}

android {
    compileSdk = 37
    (this as com.android.build.api.dsl.LibraryExtension)
        .sourceSets
        .getByName("main")
        .manifest
        .srcFile("src/androidMain/AndroidManifest.xml")
    // The rules for this module's part of an app's file calls (generated by :benchmark-android-app:distributeBaselineProfile),
    // packaged into the AAR so an app's own baseline profile picks them up.
    (this as com.android.build.api.dsl.LibraryExtension)
        .sourceSets
        .getByName("main")
        .baselineProfiles
        .srcDir("src/androidMain/baselineProfiles")
    defaultConfig {
        minSdk = 28
    }
    namespace = "com.ditchoom.file"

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

afterEvaluate {
    val java21 =
        kotlin
            .jvm()
            .compilations["java21"]
            .output.allOutputs
    tasks.named<Jar>("jvmJar") {
        manifest { attributes("Multi-Release" to "true") }
        into("META-INF/versions/21") { from(java21) }
    }
    // Class folders have no versions, so the tests get the newer class first, as a JDK 21 gets it out of the jar. A launcher below 21
    // (-PjvmTestLauncher=17) reads the jar's base classes only: it cannot load the newer ones.
    tasks.withType<Test>().matching { it.name.startsWith("jvm") }.configureEach {
        val newer = javaLauncher.map { it.metadata.languageVersion.asInt() >= 21 }
        dependsOn(newer.map { if (it) listOf("compileJava21KotlinJvm") else emptyList() })
        classpath = files(newer.map { if (it) java21 else files() }) + classpath
    }
}

// --- Publishing --- (coordinates from io/gradle.properties; signing as for the sibling modules)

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

// The Node engine's tests (com.ditchoom.file.Node*, 69 of them in src/jsTest) use Node's file system, child processes and `process`: the
// browser test task compiles the same source set and used to run them, each failing with "process is not defined". They run in jsNodeTest.
// Excluded here by name, in the build, so the browser lane counts only what a browser can run.
tasks.named<org.jetbrains.kotlin.gradle.targets.js.testing.KotlinJsTest>("jsBrowserTest") {
    filter.excludeTestsMatching("com.ditchoom.file.Node*")
}
