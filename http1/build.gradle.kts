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

layer(LayerGroup.Protocols) {
    // the HTTP message and codec types HTTP/1.1 speaks; api
    mayUse(":http-core")
}

// :http1 (com.ditchoom:http1, package com.ditchoom.http.h1): the HTTP/1.1 wire (RFC 9112). Request and response head
// parsers and writers for both roles, the body-framing decision (Content-Length, Transfer-Encoding, the smuggling
// rules), and the chunked coding with its trailers. Pure: no I/O, and no source names kotlinx-coroutines
// (CoreDefaultsCheck rule `http-machine-coroutines`; the library is on the classpath through http-core's :io). Everything public is @ExperimentalHttpApi until the family's 1.0 bar.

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
                useMocha { timeout = "30s" }
            }
        }
    }
    wasmJs {
        browser()
        nodejs {
            testTask {
                useMocha { timeout = "30s" }
            }
        }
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
            api(project(":http-core"))
        }
        // Baselines for the head-parser benchmark (H1Bench), never on a main classpath.
        jvmTest.dependencies {
            implementation("com.squareup.okhttp3:okhttp-jvm:5.3.2")
            implementation("io.netty:netty-codec-http:${providers.gradleProperty("nettyVersion").get()}")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(project(":sans-io-testkit"))
            // WaitSuite: the scenarios in which a wait must have one end.
            implementation(project(":io-testkit"))
            // The HTTP/1.1 client contracts (Http1KeepAliveContract and the other suites) every HTTP/1.1 engine runs, run on this one.
            implementation(project(":http1-testkit"))
            // The rules of a request's fields every HTTP version answers the same (h2spec's 8.1.2 rows, moved down); this module runs them.
            implementation(project(":http-testkit"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.coroutines.test)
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
    namespace = "com.ditchoom.http.h1"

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

// --- Publishing --- (coordinates from http1/gradle.properties; signing as for the sibling modules)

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

// `-PallocTestJvmArgs="-XX:TieredStopAtLevel=1"` reruns the allocation gate without C2's escape analysis, so a gate that
// only passes because C2 removed an allocation shows it.
tasks.named<Test>("jvmTest") {
    providers.gradleProperty("allocTestJvmArgs").orNull?.let { extra -> jvmArgs(extra.split(" ")) }
}

// The head-parser benchmark runs outside Gradle, pinned to cores, on the JDK the run names (JDK 25 for reported numbers):
// this task writes its classpath; run `java -cp @build/h1-bench.classpath com.ditchoom.http.h1.H1BenchKt`.
val h1BenchClasspath by tasks.registering {
    description = "Writes the classpath of the HTTP/1.1 head-parser benchmark (jvmTest) to build/h1-bench.classpath"
    val compilation = kotlin.jvm().compilations.getByName("test")
    dependsOn(compilation.compileAllTaskName)
    val files = compilation.output.allOutputs + compilation.runtimeDependencyFiles!!
    val out = layout.buildDirectory.file("h1-bench.classpath")
    outputs.file(out)
    doLast { out.get().asFile.writeText(files.files.joinToString(File.pathSeparator)) }
}

// --- Coverage-guided fuzzing (Jazzer) ----------------------------------------
// `http1ClientFuzz` drives H1ClientFuzzer (src/jvmTest): the client connection machine over the response parser, the
// framing decision and the chunked decoder; `http1ServerFuzz` drives H1ServerFuzzer, the server connection machine over
// the request parser, where request smuggling would live. Both check the split-invariance and no-leak invariants on
// every input. Same convention as http3's `http3CodecFuzz`: Jazzer is runtime-only (a dedicated configuration),
// the target takes `byte[]`, the committed seed corpus (fuzz/corpus/<name>) starts every run warm, and new inputs and
// crash repros go under build/. Run either with -Phttp1FuzzSeconds=<n> (default 60).
val http1JazzerConfig =
    configurations.create("jazzer") {
        isCanBeConsumed = false
        isCanBeResolved = true
    }
dependencies { add("jazzer", libs.jazzer) }

fun registerHttp1Fuzz(
    task: String,
    target: String,
    corpus: String,
    what: String,
) = tasks.register<JavaExec>(task) {
    group = "verification"
    description = "Coverage-guided Jazzer fuzzing of $what ($target). Configure runtime with -Phttp1FuzzSeconds=<n> (default 60)."
    dependsOn("jvmTestClasses")

    val jvmTestCompilation = kotlin.jvm().compilations["test"]
    classpath =
        files(
            jvmTestCompilation.output.allOutputs,
            jvmTestCompilation.runtimeDependencyFiles,
        ) + http1JazzerConfig

    mainClass.set("com.code_intelligence.jazzer.Jazzer")

    val maxSeconds = providers.gradleProperty("http1FuzzSeconds").orElse("60")
    val corpusDir = projectDir.resolve("fuzz/corpus/$corpus")
    val workDir = layout.buildDirectory.dir("fuzz/$corpus")
    // Jazzer writes its Java reproducer into the working directory: keep it under build/ with the crash files.
    workingDir = workDir.get().asFile

    doFirst {
        workDir
            .get()
            .asFile
            .resolve("corpus")
            .mkdirs()
    }

    argumentProviders.add {
        val work = workDir.get().asFile
        listOf(
            "--target_class=com.ditchoom.http.h1.fuzz.$target",
            "--instrumentation_includes=com.ditchoom.http.**",
            "-print_final_stats=1",
            "-artifact_prefix=${work.absolutePath}/",
            "-max_total_time=${maxSeconds.get()}",
            work.resolve("corpus").absolutePath,
            corpusDir.absolutePath,
        )
    }
}

registerHttp1Fuzz("http1ClientFuzz", "H1ClientFuzzer", "h1-client", "the HTTP/1.1 client connection")
registerHttp1Fuzz("http1ServerFuzz", "H1ServerFuzzer", "h1-server", "the HTTP/1.1 server connection")
