import com.ditchoom.conventions.LayerGroup
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    id("org.jetbrains.kotlinx.benchmark")
    signing
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Protocols) {
    // the HTTP message and codec types HTTP/2 speaks; api
    mayUse(":http-core")
}

// :http2 (com.ditchoom:http2, package com.ditchoom.http.h2): the HTTP/2 wire (RFC 9113) and HPACK (RFC 7541), client
// role. Frames, SETTINGS, connection and stream flow control, the stream states, GOAWAY, RST_STREAM and PING, over the
// version-neutral exchange seam of http-core. Pure: no I/O, and no source names kotlinx-coroutines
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
        // JMH benchmarks (src/jvmBenchmark): HPACK against OkHttp's on the hpack-test-case vectors. Its own compilation,
        // never published; it reads the decoder's internals and the vectors' loader from the test compilation.
        val main = compilations.getByName("main")
        val test = compilations.getByName("test")
        compilations.create("benchmark") {
            associateWith(main)
            associateWith(test)
            defaultSourceSet {
                kotlin.srcDir("src/jvmBenchmark/kotlin")
                resources.srcDir("src/jvmTest/resources")
                dependencies {
                    implementation(
                        "org.jetbrains.kotlinx:kotlinx-benchmark-runtime:${providers.gradleProperty("kotlinxBenchmarkVersion").get()}",
                    )
                    implementation("com.squareup.okhttp3:okhttp-jvm:5.3.2")
                    implementation(kotlin("test"))
                }
            }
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
        // Interop peers (real HTTP/2 servers, h2c with prior knowledge), and the socket transport the interop runs
        // over, never on a main classpath.
        jvmTest.dependencies {
            implementation("io.netty:netty-codec-http2:${providers.gradleProperty("nettyVersion").get()}")
            // OkHttp's HPACK, the baseline HpackComparisonTest measures this module's against.
            implementation("com.squareup.okhttp3:okhttp-jvm:5.3.2")
            implementation(project(":tcp"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(project(":sans-io-testkit"))
            // The frames the real h2spec sent (147 cases, recorded) and the table every HTTP/2 server engine runs; this module's server runs them.
            implementation(project(":http2-testkit"))
            // The rules of a request's fields every HTTP version answers the same (h2spec's 8.1.2 rows, moved down); this module runs them.
            implementation(project(":http-testkit"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

// `./gradlew :http2:jvmBenchmarkHpackBenchmark` runs the HPACK A/B in place; for -prof gc, a profiler or a pinned machine,
// build `:http2:jvmBenchmarkBenchmarkJar` and run `java -jar http2/build/benchmarks/jvmBenchmark/jars/*-JMH.jar`.
benchmark {
    targets {
        register("jvmBenchmark") {
            this as kotlinx.benchmark.gradle.JvmBenchmarkTarget
            jmhVersion = providers.gradleProperty("jmhVersion").get()
        }
    }
    configurations {
        register("hpack") {
            include(".*Hpack.*")
            warmups = 5
            iterations = 10
            iterationTime = 1
            iterationTimeUnit = "s"
            reportFormat = "json"
            advanced("jvmForks", 2)
        }
    }
}

// buffer is a multi-release jar (its JDK 21 layer); the fat JMH jar must say so or a JVM loads only the JDK 8 classes.
afterEvaluate {
    tasks.named<org.gradle.jvm.tasks.Jar>("jvmBenchmarkBenchmarkJar") {
        manifest { attributes("Multi-Release" to "true") }
        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/*.EC")
    }
}

// Third-party notice: the HPACK static table (RFC 7541 Appendix A) is copied from an IETF RFC (code components, Revised BSD), and its licence travels with the artifact:
// META-INF/third-party/http2/ietf-rfc.md in the jar and the aar, and `ThirdPartyNotices.TEXTS` in the klibs (see GenerateThirdPartyNoticeHolder).
val thirdPartyNoticesDir = layout.buildDirectory.dir("generated/third-party-notices")
val syncThirdPartyNotices by tasks.registering(Sync::class) {
    from(rootProject.file("THIRD_PARTY_NOTICES/ietf-rfc.md")) { into("META-INF/third-party/http2") }
    into(thirdPartyNoticesDir)
}
val thirdPartyNoticeFiles = files(thirdPartyNoticesDir).builtBy(syncThirdPartyNotices)
// AGP's source set does not carry a file collection's task dependency: the tasks that read Java resources wait for it.
tasks.configureEach { if (name.contains("JavaRes")) dependsOn(syncThirdPartyNotices) }
val thirdPartyNoticeHolderDir = layout.buildDirectory.dir("generated/third-party-notice-holder/nativeMain")
val generateThirdPartyNoticeHolder by tasks.registering(com.ditchoom.conventions.GenerateThirdPartyNoticeHolder::class) {
    notices.from(rootProject.file("THIRD_PARTY_NOTICES/ietf-rfc.md"))
    artifactId.set("http2")
    packageName.set("com.ditchoom.http.h2")
    about.set("The licence of the HPACK static table (RFC 7541 Appendix A).")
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
    namespace = "com.ditchoom.http.h2"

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

// --- Publishing --- (coordinates from http2/gradle.properties; signing as for the sibling modules)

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

// The allocation gate again without C2 (`check` runs it; CI lists it beside jvmTest).
val jvmAllocationC1Test by tasks.registering(Test::class) {
    description = "Runs the HTTP/2 allocation gate with -XX:TieredStopAtLevel=1 (no C2)"
    group = "verification"
    dependsOn("compileTestKotlinJvm")
    jvmArgs("-XX:TieredStopAtLevel=1")
}
afterEvaluate {
    val jvmTestTask = tasks.named<Test>("jvmTest").get()
    tasks.named<Test>("jvmAllocationC1Test") {
        testClassesDirs = jvmTestTask.testClassesDirs
        classpath = jvmTestTask.classpath
        filter {
            includeTestsMatching("*H2AllocationTest")
            includeTestsMatching("*H2ServerAllocationTest")
        }
    }
}
tasks.named("check") { dependsOn(jvmAllocationC1Test) }

// --- Coverage-guided fuzzing (Jazzer) ----------------------------------------
// `http2ClientFuzz` drives H2ClientFuzzer (src/jvmTest): the client connection machine over the frame reader, HPACK
// decoding and the stream states, with the split-invariance and no-leak invariants checked on every input.
// Same convention as http3's `http3CodecFuzz`: Jazzer is runtime-only (a dedicated configuration), the target
// takes `byte[]`, the committed seed corpus (fuzz/corpus/h2-client) starts every run warm, and new inputs and crash
// repros go under build/. Run it with -Phttp2FuzzSeconds=<n> (default 60).
val http2JazzerConfig =
    configurations.create("jazzer") {
        isCanBeConsumed = false
        isCanBeResolved = true
    }
dependencies { add("jazzer", libs.jazzer) }

val http2FuzzCorpusDir = projectDir.resolve("fuzz/corpus/h2-client")
val http2FuzzWorkDir = layout.buildDirectory.dir("fuzz/h2-client")

tasks.register<JavaExec>("http2ClientFuzz") {
    group = "verification"
    description = "Coverage-guided Jazzer fuzzing of the HTTP/2 client connection (H2ClientFuzzer). " +
        "Configure runtime with -Phttp2FuzzSeconds=<n> (default 60)."
    dependsOn("jvmTestClasses")

    val jvmTestCompilation = kotlin.jvm().compilations["test"]
    classpath =
        files(
            jvmTestCompilation.output.allOutputs,
            jvmTestCompilation.runtimeDependencyFiles,
        ) + http2JazzerConfig

    mainClass.set("com.code_intelligence.jazzer.Jazzer")
    maxHeapSize = "1g"

    val maxSeconds = providers.gradleProperty("http2FuzzSeconds").orElse("60")
    val corpusDir = http2FuzzCorpusDir
    val workDir = http2FuzzWorkDir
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
            "--target_class=com.ditchoom.http.h2.fuzz.H2ClientFuzzer",
            "--instrumentation_includes=com.ditchoom.http.**",
            "-print_final_stats=1",
            "-artifact_prefix=${work.absolutePath}/",
            "-max_total_time=${maxSeconds.get()}",
            // The JVM's heap is bounded below; libFuzzer's RSS cap then only catches a real leak, not GC headroom.
            "-rss_limit_mb=4096",
            work.resolve("corpus").absolutePath,
            corpusDir.absolutePath,
        )
    }
}
