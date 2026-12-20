import com.ditchoom.conventions.LayerGroup
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    signing
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Support) {
    // the io stream contracts this kit binds to a WebTransport session; api
    mayUse(":io-testkit")
    // recordedBlocking and the failure evidence the engine runs write; tests only
    mayUse(":testkit")
}

// :webtransport-testkit (com.ditchoom:webtransport-testkit, package com.ditchoom.webtransport.testkit): the conformance kit of a
// WebTransport session. `.contract` binds the io stream contracts (BidiStream, ResettableSendStream, StoppableReceiveStream,
// BidiStreams, UniStreams) to a session's streams and adds the WebTransport cases (application error codes across the whole 32-bit
// range, a session's close and the streams it cuts). An engine runs them by implementing WebTransportContractRig: this module's
// own tests do it against the real HTTP/3 engine on QUIC (quiche), on the JVM and on Apple (macOS).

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
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    jvm {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }

    if (appleTargets) {
        macosArm64()
    }

    if (linuxTargets) {
        linuxX64()
        linuxArm64()
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        all {
            languageSettings.optIn("kotlin.concurrent.atomics.ExperimentalAtomicApi")
            languageSettings.optIn("com.ditchoom.io.ExperimentalIoApi")
            languageSettings.optIn("com.ditchoom.io.InternalIoApi")
            languageSettings.optIn("com.ditchoom.http.ExperimentalHttpApi")
        }
        commonMain.dependencies {
            api(project(":webtransport"))
            api(project(":io-testkit"))
            api(libs.kotlinx.coroutines.test)
            // api: the contract kits are test classes their users subclass, so kotlin-test's annotations are their API.
            api(kotlin("test"))
        }
        // The engine runs: the HTTP/3 session over quiche, on the platforms that have both (the JVM and the native targets).
        // One source dir, shared by jvmTest and the native test set, because commonTest would also compile for targets with no engine.
        jvmTest {
            kotlin.srcDir("src/engineTest/kotlin")
            dependencies {
                implementation(project(":http3"))
                implementation(project(":quic-quiche"))
                implementation(project(":testkit"))
                implementation(libs.kotlinx.coroutines.debug)
            }
        }
        findByName("nativeTest")?.apply {
            kotlin.srcDir("src/engineTest/kotlin")
            dependencies {
                implementation(project(":http3"))
                implementation(project(":quic-quiche"))
                implementation(project(":testkit"))
            }
        }
        // kotlin-test's @Test is an expect annotation; on the JVM a main compilation is not given a JUnit variant the way a test
        // compilation is. Both frameworks' annotations are compiled in and neither framework is published as a dependency: the
        // consumer's test runtime picks (the same arrangement as :io-testkit).
        jvmMain.dependencies {
            compileOnly(kotlin("test-junit"))
            compileOnly(libs.junit.jupiter.api)
        }
    }
}

// The engine's native library on the JVM test classpath: :quic-quiche stages it onto its own jvmTest classpath but does not export
// it to dependents (as :http3 does for its loopback tests).
afterEvaluate {
    val quicProject = project(":quic-quiche")
    val stagedNatives = quicProject.layout.buildDirectory.dir("generated-native-resources/jvmMain")
    tasks.named<org.gradle.api.tasks.testing.Test>("jvmTest").configure {
        dependsOn(quicProject.tasks.named("stageQuicheNativeResources"))
        classpath += files(stagedNatives)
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
