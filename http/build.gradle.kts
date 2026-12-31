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

layer(LayerGroup.ClientsAndAdapters)

// :http (com.ditchoom:http, package com.ditchoom.http.client): the HTTP client named after its protocol. `Http(transport)`:
// pooled HTTP/1.1 connections (http1's machine, one sans-io Session each) on any sans-io Transport, typed results
// (Outcome), body codecs, and the staged Exchange a KSP-generated API client (:http-ksp) drives.
// Everything public is @ExperimentalHttpApi until the HTTP family's 1.0 bar.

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
        // WholeResponseSuite cuts responses at every byte: seconds a test on a slow runner, past Mocha's own 2.
        nodejs { testTask { useMocha { timeout = "60s" } } }
    }
    // No sockets here (the TCP actuals throw, as in a JS browser): the loopback tests bind and dial a real listener.
    val socketTests =
        listOf(
            "com.ditchoom.http.EveryRunComesBackTest",
            "com.ditchoom.http.h2.server.Http2ServerLoopbackTest",
            "com.ditchoom.http.h2.server.Http2ServerContractTest",
            "com.ditchoom.http.h1.server.Http1ServerContractTest",
            "com.ditchoom.http.serving.BindHttpBy*",
            "com.ditchoom.http.client.contract.Http11LoopbackContractTest",
            "com.ditchoom.http.client.contract.Http2LoopbackContractTest",
        )
    wasmJs {
        browser { testTask { socketTests.forEach(filter::excludeTestsMatching) } }
        // WholeResponseSuite cuts responses at every byte: seconds a test on a slow runner, past Mocha's own 2.
        nodejs {
            testTask {
                socketTests.forEach(filter::excludeTestsMatching)
                useMocha { timeout = "60s" }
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
            languageSettings.optIn("com.ditchoom.http.client.HttpBindingApi")
            languageSettings.optIn("com.ditchoom.io.ExperimentalIoApi")
        }
        commonMain.dependencies {
            // api: http1's settings, sans-io-call's results and interceptors and the transport's Deadline are in this
            // module's signatures.
            api(project(":http1"))
            // Http2Connection runs http2's client machine; its codes and stream ids are in this module's signatures.
            api(project(":http2"))
            api(project(":sans-io-call"))
            api(project(":"))
            // bindHttp2 binds a TCP listener: its TLS config (TlsServerConfig) is in this module's signatures.
            api(project(":tcp"))
            // A codec's DecodeException is a body decoder refusing the content (Undecodable), not a bug.
            implementation(libs.buffer.codec)
            // Answers come packed with gzip unless the application says otherwise.
            implementation(libs.buffer.compression)
        }
        // The pump threads (Pumps.jvm.kt) on the JVM and Android; elsewhere connections pump on Dispatchers.Default.
        val commonJvmMain by creating { dependsOn(commonMain.get()) }
        jvmMain.get().dependsOn(commonJvmMain)
        androidMain.get().dependsOn(commonJvmMain)
        val nonJvmMain by creating { dependsOn(commonMain.get()) }
        jsMain.get().dependsOn(nonJvmMain)
        wasmJsMain.get().dependsOn(nonJvmMain)
        if (appleTargets || linuxTargets) nativeMain.get().dependsOn(nonJvmMain)
        // The whole-response contract, one suite for every HTTP version: another module's tests add the same folder.
        commonTest {
            kotlin.srcDir("src/wholeResponse/kotlin")
            kotlin.srcDir("../test-shared/http-serving/kotlin")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(project(":sans-io-testkit"))
            // cancelledAtEveryStep: an open whose caller leaves at any of its steps.
            implementation(project(":io-testkit"))
            // The server contract every version's server answers (HttpServerContract), run here against the HTTP/2 server.
            implementation(project(":http-testkit"))
        }
        // The pump threads under real sockets: a blocked connection thread against the others (PumpedDeliveryTest).
        jvmTest.dependencies {
            implementation(project(":tcp"))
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
    namespace = "com.ditchoom.http.client"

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

// --- Publishing --- (coordinates from http/gradle.properties; signing as for the sibling modules)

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

// Lincheck model checking runs in its own task on a clean JVM (it fails open under another agent), as for :sans-io.
val lincheckTest by tasks.registering(Test::class) {
    description = "Model checks the pool's permits with Lincheck (runs on a JVM with no other agents)"
    group = "verification"
    dependsOn("compileTestKotlinJvm")
}
afterEvaluate {
    dependencies.add("jvmTestImplementation", libs.lincheck)
    val jvmTestTask = tasks.named<Test>("jvmTest").get()
    tasks.named<Test>("lincheckTest") {
        testClassesDirs = jvmTestTask.testClassesDirs
        classpath = jvmTestTask.classpath
        filter { includeTestsMatching("*Lincheck*") }
    }
    tasks.named<Test>("jvmTest") {
        filter {
            excludeTestsMatching("*Lincheck*")
            isFailOnNoMatchingTests = false
        }
    }
}

// The call path's allocation gate (a generated GET, C2 and -XX:TieredStopAtLevel=1) runs in :http-json, where the
// processor and a JSON codec are on the test classpath.

// The streamed body's per-piece allocation gate again with C2 off: bytes that only C2's escape analysis removes show
// here. Part of `check`.
val jvmAllocationC1Test by tasks.registering(Test::class) {
    description = "Runs the streamed body's allocation gate with -XX:TieredStopAtLevel=1 (no C2)"
    group = "verification"
    dependsOn("compileTestKotlinJvm")
    jvmArgs("-XX:TieredStopAtLevel=1")
}
afterEvaluate {
    val jvmTestTask = tasks.named<Test>("jvmTest").get()
    tasks.named<Test>("jvmAllocationC1Test") {
        testClassesDirs = jvmTestTask.testClassesDirs
        classpath = jvmTestTask.classpath
        filter { includeTestsMatching("*AllocationTest") }
    }
}
tasks.named("check") { dependsOn(jvmAllocationC1Test) }

// The follower's gate (RedirectAllocationTest) pins what C2 leaves: the JIT compiles in the background, and on a machine busy with other
// tasks the code under test is still in its C1 form, or between forms, when the window is read (measured: 104,000 and 128,000 B for the
// 48,000 B it holds once compiled, after a short warm-up; 48,000 B every time with -Xbatch, which makes a compile finish before its
// requester goes on). -Xbatch is also what AllocationWindows names as free of the compile request's own allocation.
afterEvaluate {
    tasks.named<Test>("jvmAllocationTest") { jvmArgs("-Xbatch") }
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
