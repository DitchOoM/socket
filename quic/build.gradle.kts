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

layer(LayerGroup.Contracts) {
    // the transport contract the QUIC contract specializes; api
    mayUse(":")
    // ClientMigration, QuicOptions and NetworkAtClose carry NetworkMonitor, NetworkState and NetworkId; api (owner O5: transport-network is Contracts)
    mayUse(":transport-network")
    // QuicObserved facts and the trace sink a connection tells: the trace model; api
    mayUse(":trace")
    // UDP and QUIC are datagram transports: no runtime path of theirs, however long, may reach :tcp.
    runtimeNeverReaches(":tcp")
}

// :quic is the QUIC contract: what an application and the protocols above it program against (connections, streams,
// datagrams, options, failures, 0-RTT sessions, trust, tuning, qlog and trace configuration) and QuicEngine, the seam an
// engine implements. It holds no engine and loads no native code. The engine is passed at the call site
// (`QuicConnection.connect(Quiche, ...)`), so an application that names no engine ships none; :quic-quiche is the
// engine on jvm, android, linux, macOS and iOS. js, wasmJs, tvOS and watchOS have no engine.
//
// Depends on :transport (the root module) for the connect vocabulary, the datagram close reason QuicError extends and the
// trace model (TraceSink, TraceEvent) QuicTraceCapture carries, and on :network-monitor for the migration policy. It depends
// on neither :trace, :udp, :io-loop nor any engine.

// K/N targets: Apple on a macOS host, Linux on a Linux host, unless `-PappleTargets=false` /
// `-PlinuxTargets=false` (see the root build.gradle.kts).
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

    // QuicConnection.connect and QuicListener.bind answer an Outcome a caller must read (QuicConnect.kt is @MustUseReturnValues).
    compilerOptions {
        freeCompilerArgs.add("-Xreturn-value-checker=check")
    }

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

    applyDefaultHierarchyTemplate()
    sourceSets {
        commonMain.dependencies {
            api(project(":"))
            // api: ClientMigration, QuicOptions and NetworkAtClose carry NetworkMonitor, NetworkState and NetworkId.
            api(project(":transport-network"))
            // QuicObserved facts and the trace sink a connection tells: the trace model.
            api(project(":trace"))
            implementation(libs.kotlinx.coroutines.core)
            // secure(): buffers that wipe their whole backing on free (the session ticket key).
            implementation(libs.buffer.crypto)
        }
        commonTest {
            // The buildOffTheCallersThread contract, shared with :network-monitor (neither may depend on the other).
            kotlin.srcDir("../test-shared/blocking-work/kotlin")
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.kotlinx.coroutines.test)
                implementation(project(":testkit"))
            }
        }
        // commonJvmTest: the tests that need a JVM (a thread to build off); the module has no Android unit-test target.
        jvmTest.get().kotlin.srcDir("src/commonJvmTest/kotlin")
        jvmTest.dependencies {
            // The compiler itself, to prove what does not compile (QuicMisuseDoesNotCompileTest).
            implementation("org.jetbrains.kotlin:kotlin-compiler-embeddable:${libs.versions.kotlin.get()}")
        }
        all {
            // The seam this module shares with the engine and the protocols above it.
            languageSettings.optIn("com.ditchoom.quic.InternalQuicApi")
            languageSettings.optIn("com.ditchoom.transport.InternalSocketApi")
            languageSettings.optIn("com.ditchoom.io.InternalIoApi")
            languageSettings.optIn("com.ditchoom.sansio.EngineApi")
            languageSettings.optIn("com.ditchoom.io.ExperimentalIoApi")
            languageSettings.optIn("com.ditchoom.sansio.ExperimentalSansIoApi")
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
    defaultConfig {
        minSdk = 28
    }
    namespace = "com.ditchoom.quic.api"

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

// --- Publishing ---
// Coordinates from quic/gradle.properties (artifactName=quic). Signing + Central
// upload engage only on a main-branch CI build supplying the in-memory PGP key; publishToMavenLocal
// needs none. Mirrors the sibling modules' publish setup.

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
