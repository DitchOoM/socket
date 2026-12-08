import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    signing
}

// :socket-quic is the PURE QUIC API/SPI module. The quiche engine, JNI/FFM/cinterop bindings,
// native build wiring, and the quiche test suites live in the sibling :socket-quic-quiche module.
// The default-engine entry points (connectQuic / serveQuic) live in :socket-quic-default.
//
// There is exactly ONE engine on every platform: Cloudflare quiche. On Apple, quiche runs the
// protocol and Network.framework only carries the client's UDP datagrams.
//
// This module keeps bare Apple target declarations (no cinterop, no engine sources) so the
// pure-API klibs still publish for Apple consumers; :socket-quic-quiche supplies the engine.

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

    androidTarget {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }
    jvm {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }
    js {
        browser()
        nodejs()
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
        // The module that owns the stream seam (@InternalQuicApi) opts in wholesale; everyone outside says so.
        all { languageSettings.optIn("com.ditchoom.socket.quic.InternalQuicApi") }
        commonMain.dependencies {
            api(project(":"))
            // api: MigrationPolicy, QuicOptions and NetworkAtClose carry NetworkMonitor, NetworkState and NetworkId.
            api(project(":network-monitor"))
            // TraceSink / TraceEvent live in the small :socket-trace module (NOT :socket-testkit, the
            // test/field-walk harness, which must never reach a production consumer's classpath).
            // QuicTraceCapture's public surface exposes TraceSink, so re-export it via api.
            api(project(":socket-trace"))
            implementation(libs.kotlinx.coroutines.core)
            // secure(): buffers that wipe their whole backing on free, for the minted private key.
            implementation(libs.buffer.crypto)
        }
        commonTest {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.kotlinx.coroutines.test)
                // recordedTest: a failing test writes and names its connections' flight recordings.
                implementation(project(":socket-testkit"))
            }
        }
        // Shared jvm+android test source set so the TestHelpers expect-fun actuals
        // (timeScaleEnv / isAppleKNative / shouldSkipQuicHarnessOnSimulator) are
        // declared once for both JVM-family test targets.
        val commonJvmTest by creating {
            dependsOn(commonTest.get())
        }
        jvmTest.get().dependsOn(commonJvmTest)
        jvmTest.dependencies {
            // recordedTest / recordedBlocking dump every coroutine of a failed test through DebugProbes when it is on the classpath.
            implementation(libs.kotlinx.coroutines.debug)
        }
        val androidUnitTest by getting {
            dependsOn(commonJvmTest)
            dependencies {
                implementation(kotlin("test"))
            }
        }
        androidMain.dependencies {
            // buffer-android references kotlinx.atomicfu.AtomicFU at runtime without declaring it;
            // provide it so Android consumers of the QUIC StateFlow path don't NoClassDefFoundError.
            implementation("org.jetbrains.kotlinx:atomicfu:0.33.0")
        }
    }
}

// JVM test tooling: open java.nio for the buffer native-memory path; harmless elsewhere.
tasks.withType<Test> {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    jvmArgs("--add-opens", "java.base/java.nio=ALL-UNNAMED")
}

tasks.withType<org.gradle.api.tasks.testing.AbstractTestTask>().configureEach {
    addTestListener(
        object : org.gradle.api.tasks.testing.TestListener {
            override fun beforeSuite(suite: org.gradle.api.tasks.testing.TestDescriptor) = Unit

            override fun afterSuite(
                suite: org.gradle.api.tasks.testing.TestDescriptor,
                result: org.gradle.api.tasks.testing.TestResult,
            ) = Unit

            override fun beforeTest(testDescriptor: org.gradle.api.tasks.testing.TestDescriptor) {
                logger.lifecycle("TEST START ${testDescriptor.className}.${testDescriptor.name}")
            }

            override fun afterTest(
                testDescriptor: org.gradle.api.tasks.testing.TestDescriptor,
                result: org.gradle.api.tasks.testing.TestResult,
            ) {
                logger.lifecycle(
                    "TEST ${result.resultType} ${testDescriptor.className}.${testDescriptor.name} " +
                        "(${result.endTime - result.startTime}ms)",
                )
            }
        },
    )
    testLogging {
        events("failed", "skipped")
        showExceptions = true
        showCauses = true
        showStackTraces = true
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

android {
    compileSdk = 37
    // The baseline profile this module's AAR ships (generated and split by benchmarks/android-app).
    (this as com.android.build.api.dsl.LibraryExtension)
        .sourceSets
        .getByName("main")
        .baselineProfiles
        .srcDir("src/androidMain/baselineProfiles")
    defaultConfig {
        minSdk = 28
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    namespace = "com.ditchoom.socket.quic"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// --- Publishing ---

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
