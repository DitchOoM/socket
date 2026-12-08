import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    signing
}

// :socket-quic-default is the multiplatform default QUIC bundle. It owns the public entry points
// (connectQuic / serveQuic) and selects the stack per platform:
//   jvm / android / linux → :socket-quic-quiche
//   macos / ios           → :socket-quic-quiche (NWConnection client, POSIX server)
//   tvos / watchos        → no quiche target: a connect or serve answers a typed refusal
//   js / wasmJs           → no quiche target: a connect or serve answers a typed refusal
// A consumer can `implementation(":socket-quic-default")` and call connectQuic/serveQuic on any target.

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
        commonMain.dependencies {
            api(project(":socket-quic"))
            implementation(libs.kotlinx.coroutines.core)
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
        jvmTest.dependencies {
            // recordedTest / recordedBlocking dump every coroutine of a failed test through DebugProbes when it is on the classpath.
            implementation(libs.kotlinx.coroutines.debug)
        }
        // Shared jvm+android source set: one defaultQuicEngine = QuicheEngine actual + the
        // :socket-quic-quiche backend dependency for both JVM-family targets.
        val commonJvmMain by creating {
            dependsOn(commonMain.get())
            dependencies {
                api(project(":socket-quic-quiche"))
            }
        }
        jvmMain.get().dependsOn(commonJvmMain)
        androidMain.get().dependsOn(commonJvmMain)
        androidMain.dependencies {
            // buffer-android references kotlinx.atomicfu.AtomicFU at runtime without declaring it;
            // provide it so Android consumers of the QUIC StateFlow path don't NoClassDefFoundError.
            implementation("org.jetbrains.kotlinx:atomicfu:0.33.0")
        }
        if (linuxTargets) {
            val linuxMain by getting {
                dependencies {
                    api(project(":socket-quic-quiche"))
                }
            }
        }
        if (appleTargets) {
            // macOS + iOS run the quiche engine (:socket-quic-quiche) — the same engine as
            // JVM/Android/Linux. The client's UDP datagrams ride an NWConnection; the server binds a
            // dual-stack POSIX UDP socket. tvOS/watchOS have no quiche target (Tier-3 build-std
            // deferred), so they get UnsupportedQuicEngine. Two intermediate source sets sit under the
            // default-template appleMain: quicheAppleMain (parent of macos/ios) and unsupportedAppleMain
            // (tvos/watchos).
            val appleMain by getting
            val quicheAppleMain by creating {
                dependsOn(appleMain)
                dependencies {
                    api(project(":socket-quic-quiche"))
                }
            }
            val unsupportedAppleMain by creating {
                dependsOn(appleMain)
            }
            val macosMain by getting { dependsOn(quicheAppleMain) }
            val iosMain by getting { dependsOn(quicheAppleMain) }
            val tvosMain by getting { dependsOn(unsupportedAppleMain) }
            val watchosMain by getting { dependsOn(unsupportedAppleMain) }
        }
    }
}

tasks.withType<Test> {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    jvmArgs("--add-opens", "java.base/java.nio=ALL-UNNAMED")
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
    namespace = "com.ditchoom.socket.quic.defaults"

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
