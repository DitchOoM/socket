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

layer(LayerGroup.Protocols)

// :http-core (com.ditchoom:http-core, package com.ditchoom.http): what every HTTP version shares. Method, Status and
// HttpVersion as value classes with the registries' constants, well-known field names, request and response heads,
// the field-value grammar (tokens, quoted strings, lists, Content-Length, media types), content codings, head limits
// and the HTTP failures. The machine side (everything outside `server`) is pure: no I/O and no kotlinx-coroutines in its sources (CoreDefaultsCheck rule `http-machine-coroutines`);
// `server` names the :io stream types, which bring the library. Everything public is
// @ExperimentalHttpApi until the family's 1.0 bar.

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

    compilerOptions {
        freeCompilerArgs.add("-Xreturn-value-checker=check")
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
            // api: Fields, FieldName, End, Failure and Limit are in this module's signatures.
            api(project(":sans-io"))
            // api: Host, Port and Dial are in Origin's and Url's signatures.
            api(project(":address"))
            // api: the server types (ServerExchange and friends) name SendStream and ReceiveStream. :io brings kotlinx-coroutines, so the
            // machine side stays free of it by a SOURCE rule (CoreDefaultsCheck `http-machine-coroutines`), not by the classpath.
            api(project(":io"))
            // api: NotOpened, which RequestNotSent.NoConnection holds, is in the root module's signatures.
            api(project(":"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            // The rules of a request's fields every HTTP version answers the same (h2spec's 8.1.2 rows, moved down): the shared rules run them first.
            implementation(project(":http-testkit"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

// Third-party notice: the HPACK Huffman code table (RFC 7541 Appendix B) is copied from an IETF RFC (code components, Revised BSD), and its licence travels with the artifact:
// META-INF/third-party/http-core/ietf-rfc.md in the jar and the aar, and `ThirdPartyNotices.TEXTS` in the klibs (see GenerateThirdPartyNoticeHolder).
val thirdPartyNoticesDir = layout.buildDirectory.dir("generated/third-party-notices")
val syncThirdPartyNotices by tasks.registering(Sync::class) {
    from(rootProject.file("THIRD_PARTY_NOTICES/ietf-rfc.md")) { into("META-INF/third-party/http-core") }
    into(thirdPartyNoticesDir)
}
val thirdPartyNoticeFiles = files(thirdPartyNoticesDir).builtBy(syncThirdPartyNotices)
// AGP's source set does not carry a file collection's task dependency: the tasks that read Java resources wait for it.
tasks.configureEach { if (name.contains("JavaRes")) dependsOn(syncThirdPartyNotices) }
val thirdPartyNoticeHolderDir = layout.buildDirectory.dir("generated/third-party-notice-holder/nativeMain")
val generateThirdPartyNoticeHolder by tasks.registering(com.ditchoom.conventions.GenerateThirdPartyNoticeHolder::class) {
    notices.from(rootProject.file("THIRD_PARTY_NOTICES/ietf-rfc.md"))
    artifactId.set("http-core")
    packageName.set("com.ditchoom.http")
    about.set("The licence of the HPACK Huffman code table (RFC 7541 Appendix B).")
    outputDir.set(thirdPartyNoticeHolderDir)
}
kotlin.sourceSets.named("commonMain") { resources.srcDir(thirdPartyNoticeFiles) }
kotlin.sourceSets.matching { it.name == "nativeMain" }.configureEach {
    kotlin.srcDir(generateThirdPartyNoticeHolder.map { thirdPartyNoticeHolderDir })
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
        .resources
        .srcDir(thirdPartyNoticeFiles)
    defaultConfig {
        minSdk = 28
    }
    namespace = "com.ditchoom.http"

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

// --- Publishing --- (coordinates from http-core/gradle.properties; signing as for the sibling modules)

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
