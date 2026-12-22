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

layer(LayerGroup.Support) {
    // the MachineHarness and conformance tables the HTTP/2 server contract drives a machine with; api
    mayUse(":sans-io-testkit")
}

// :http2-testkit (com.ditchoom:http2-testkit, package com.ditchoom.http.h2.testkit): the HTTP/2 conformance kit. It holds the
// frames the real h2spec (summerwind/h2spec v2.6.0, MIT) sent to a server, recorded as `socket-recording v5` SYNTHETIC files
// (`fixtures/h2spec`, one file per case), their Kotlin holder for the platforms that cannot read files, the h2spec notice
// (`META-INF/third-party/http2-testkit/h2spec.md`), the frame pacer that replays them, and the contract a server engine runs.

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

// The h2spec notice ships in every artifact of the kit: under META-INF/third-party/http2-testkit in the jar and the aar, and as H2SpecFixtureData.NOTICE
// (generated into the Kotlin holder) for the klibs. The fixtures are files too: fixtures/h2spec in the jar.
val kitResourcesDir = layout.buildDirectory.dir("generated/kit-resources")
val kitResources by tasks.registering(Sync::class) {
    from(rootProject.file("THIRD_PARTY_NOTICES/h2spec.md")) { into("META-INF/third-party/http2-testkit") }
    from("fixtures") { into("fixtures") }
    into(kitResourcesDir)
}
val kitResourceFiles = files(kitResourcesDir).builtBy(kitResources)
// AGP's source set does not carry a file collection's task dependency: the tasks that read Java resources wait for it.
tasks.configureEach { if (name.contains("JavaRes")) dependsOn(kitResources) }

kotlin {
    jvmToolchain(25)

    // Every Outcome a link answers is one a caller must read.
    compilerOptions {
        freeCompilerArgs.add("-Xreturn-value-checker=check")
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    androidTarget {
        publishLibraryVariants("release")
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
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

    applyDefaultHierarchyTemplate()
    sourceSets {
        all {
            languageSettings.optIn("kotlin.concurrent.atomics.ExperimentalAtomicApi")
            languageSettings.optIn("com.ditchoom.sansio.ExperimentalSansIoApi")
            languageSettings.optIn("com.ditchoom.http.ExperimentalHttpApi")
            languageSettings.optIn("com.ditchoom.http.InternalHttpApi")
        }
        commonMain.dependencies {
            api(project(":http2"))
            api(project(":sans-io-testkit"))
            // api: the contract kits are test classes their users subclass, so kotlin-test's annotations are their API.
            api(kotlin("test"))
        }
        // kotlin-test's @Test is an expect annotation; on the JVM a main compilation is not given a JUnit variant the way a test
        // compilation is. Both frameworks' annotations are compiled in (kotlin-test-junit's @Test is JUnit 4's; JupiterTest is
        // JUnit 5's) and neither framework is published as a dependency: the consumer's test runtime picks, and an annotation
        // whose class is absent is ignored. (The same arrangement as :sans-io-testkit's ContractSuite.)
        jvmMain.dependencies {
            compileOnly(kotlin("test-junit"))
        }
        androidMain.dependencies {
            compileOnly(kotlin("test-junit"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        // JVM and Android share one source set; the default hierarchy template has no such intermediate.
        val commonJvmMain by creating {
            dependsOn(commonMain.get())
        }
        jvmMain.get().dependsOn(commonJvmMain)
        androidMain.get().dependsOn(commonJvmMain)
        jvmMain.get().resources.srcDir(kitResourceFiles)
    }
}

android {
    compileSdk = 37
    (this as com.android.build.api.dsl.LibraryExtension)
        .sourceSets
        .getByName("main")
        .apply {
            manifest.srcFile("src/androidMain/AndroidManifest.xml")
            resources.srcDir(kitResourceFiles)
        }
    defaultConfig {
        minSdk = 28
    }
    namespace = "com.ditchoom.http.h2.testkit"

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

// --- Publishing --- (coordinates from this module's gradle.properties; signing as for the sibling modules)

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
