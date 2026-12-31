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
    // the connectivity types (NetworkId, NetworkState) it adapts live in the root contract; api
    mayUse(":")
    // the platform network monitor it adapts to the contract; api
    mayUse(":network-monitor")
    // TracedNetworkConversions: the trace model projections of a network; api
    mayUse(":trace")
}

// :transport-network: the one module that depends on both the transport (root) and :network-monitor. The transport, :tcp,
// :udp and :io never depend on the monitor; what joins the two lives here: `withNetworkMonitor`, the redial hints a
// monitor gives a waiting session, the network observations, `NetworkId.binding()`, and the conversions between the
// monitor's states and the transport's trace values.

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
        all {
            languageSettings.optIn("com.ditchoom.transport.InternalSocketApi")
            languageSettings.optIn("com.ditchoom.network.InternalNetworkApi")
            languageSettings.optIn("com.ditchoom.sansio.EngineApi")
        }
        commonMain.dependencies {
            api(project(":"))
            api(project(":network-monitor"))
            // TracedNetworkConversions: the trace model's Traced* projections of a network.
            api(project(":trace"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.coroutines.test)
            implementation(project(":testkit"))
            implementation(project(":sans-io-testkit"))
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
    namespace = "com.ditchoom.transport.network"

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
// Coordinates from transport-network/gradle.properties. Signing + Central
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

// Lincheck model checking runs in its own task on a clean JVM (it fails open under another agent), as for :sans-io.
val lincheckTest by tasks.registering(Test::class) {
    description = "Model checks the pace of a radio's claims with Lincheck (runs on a JVM with no other agents)"
    group = "verification"
    dependsOn("compileTestKotlinJvm")
}

// Compares two deciders of routes over the recordings of real phones, which are nobody's but their owner's: they are named by a folder and
// never part of a build. Not run by any other task, and red without the folder: a comparison of nothing is no comparison.
val recordedRoutesTest by tasks.registering(Test::class) {
    description = "Compares the deciders of routes over recordings: -PrecordedRoutes=<folder> [-PrecordedRoutesReport=<file>]"
    group = "verification"
    dependsOn("compileTestKotlinJvm")
    val folder = providers.gradleProperty("recordedRoutes")
    val report =
        providers.gradleProperty("recordedRoutesReport").orElse(
            layout.buildDirectory.file("recorded-routes.txt").map {
                it.asFile.path
            },
        )
    maxHeapSize = "6g"
    outputs.upToDateWhen { false }
    doFirst {
        val named =
            folder.orNull
                ?: throw GradleException(
                    "recordedRoutesTest compares nothing without recordings: name their folder with -PrecordedRoutes=<folder>",
                )
        if (!File(named).isDirectory) throw GradleException("recordedRoutesTest: no folder $named")
        systemProperty("route.recordings", named)
        systemProperty("route.report", report.get())
    }
}
afterEvaluate {
    dependencies.add("jvmTestImplementation", libs.lincheck)
    val jvmTestTask = tasks.named<Test>("jvmTest").get()
    tasks.named<Test>("lincheckTest") {
        testClassesDirs = jvmTestTask.testClassesDirs
        classpath = jvmTestTask.classpath
        filter { includeTestsMatching("*Lincheck*") }
    }
    tasks.named<Test>("recordedRoutesTest") {
        testClassesDirs = jvmTestTask.testClassesDirs
        classpath = jvmTestTask.classpath
        filter { includeTestsMatching("*RecordedRoutesTests") }
    }
    tasks.named<Test>("jvmTest") {
        filter {
            excludeTestsMatching("*Lincheck*")
            excludeTestsMatching("*RecordedRoutesTests")
            isFailOnNoMatchingTests = false
        }
    }
}
