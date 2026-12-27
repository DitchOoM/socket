pluginManagement {
    // The layering convention plugin (com.ditchoom.conventions). Built from source, never published; applied by no module yet.
    includeBuild("build-logic/conventions")
    repositories {
        // The com.ditchoom.boringssl.provision plugin now ships to the Gradle Plugin Portal + Maven
        // Central (stable), so it resolves through gradlePluginPortal()/mavenCentral() below at the
        // pinned version (see provisionVersion). This scoped mavenLocal is retained only for local dev
        // against an unreleased -SNAPSHOT publish (e.g. :boringssl-provision:publishToMavenLocal on
        // alien1): its content filter admits ONLY the com.ditchoom.boringssl.* groups, so an unrelated
        // ~/.m2 artifact can never shadow a real Portal/Central dependency (a bare mavenLocal() would).
        // It is a no-op for the stable default resolve; drop it entirely if -SNAPSHOT dev is not needed.
        mavenLocal {
            content { includeGroupByRegex("com\\.ditchoom\\.boringssl.*") }
        }
        google {
            content {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        gradlePluginPortal()
        mavenCentral()
    }
    // Pin the provision plugin version from a property so the same build drives a local -SNAPSHOT dev
    // publish + the published stable release. Default is the current stable (resolved from the Portal).
    val provisionVersion = providers.gradleProperty("boringsslPluginVersion").orNull ?: "0.0.6"
    // The benchmark plugins' versions live in gradle.properties, not gradle/libs.versions.toml: that
    // file is hashed into the konan, BoringSSL, quiche and cargo cache keys, so a benchmark-only bump
    // there would rebuild every native cache on CI for nothing.
    val kotlinxBenchmarkVersion = providers.gradleProperty("kotlinxBenchmarkVersion").get()
    val androidxBenchmarkVersion = providers.gradleProperty("androidxBenchmarkVersion").get()
    val pokoVersion = providers.gradleProperty("pokoVersion").get()
    // The module that implements each plugin this build requests. A plugin resolves straight from its
    // module, never through its marker: a marker's POM names a jar that does not exist, Gradle keeps
    // that "not found" answer for only 24 hours, and so every build on a Gradle cache older than a day
    // asks the repository for the jar again; for a plugin the portal forwards to Maven Central
    // (maven-publish, KSP, boringssl-provision), Central answers that request, 429 included.
    // .github/scripts/plugins-from-cache.sh checks that the build's plugins resolve with the network closed.
    val pluginModules =
        mapOf(
            "org.gradle.toolchains.foojay-resolver-convention" to "org.gradle.toolchains:foojay-resolver",
            "com.gradle.develocity" to "com.gradle:develocity-gradle-plugin",
            "org.jetbrains.kotlin.multiplatform" to "org.jetbrains.kotlin:kotlin-gradle-plugin",
            "org.jetbrains.kotlin.jvm" to "org.jetbrains.kotlin:kotlin-gradle-plugin",
            "com.android.library" to "com.android.tools.build:gradle",
            "com.android.application" to "com.android.tools.build:gradle",
            "com.android.test" to "com.android.tools.build:gradle",
            "org.jlleitschuh.gradle.ktlint" to "org.jlleitschuh.gradle:ktlint-gradle",
            "com.vanniktech.maven.publish" to "com.vanniktech:gradle-maven-publish-plugin",
            "org.jetbrains.dokka" to "org.jetbrains.dokka:dokka-gradle-plugin",
            "com.google.devtools.ksp" to "com.google.devtools.ksp:symbol-processing-gradle-plugin",
            "com.ditchoom.boringssl.provision" to "com.ditchoom.boringssl:boringssl-provision",
            "org.jetbrains.kotlinx.benchmark" to "org.jetbrains.kotlinx:kotlinx-benchmark-plugin",
            "androidx.benchmark" to "androidx.benchmark:benchmark-gradle-plugin",
            "androidx.baselineprofile" to "androidx.benchmark:benchmark-baseline-profile-gradle-plugin",
            "dev.drewhamilton.poko" to "dev.drewhamilton.poko:poko-gradle-plugin",
        )
    resolutionStrategy {
        eachPlugin {
            val id = requested.id.id
            val version =
                when (id) {
                    "com.ditchoom.boringssl.provision" -> provisionVersion
                    "org.jetbrains.kotlinx.benchmark" -> kotlinxBenchmarkVersion
                    "androidx.benchmark", "androidx.baselineprofile" -> androidxBenchmarkVersion
                    "dev.drewhamilton.poko" -> pokoVersion
                    else -> requested.version
                }
            // A request without a version is a core plugin or one already on the classpath: nothing to resolve.
            if (version != null) {
                val module =
                    pluginModules[id]
                        ?: throw GradleException(
                            "Plugin '$id' has no entry in settings.gradle.kts pluginModules; add the module its marker names.",
                        )
                useModule("$module:$version")
            }
        }
    }
}

rootProject.name = "socket"
include(":network-monitor")
include(":transport-network")
include(":quic")
include(":quic-quiche")
for (host in listOf("linux-x64", "linux-arm64", "macos-x64", "macos-arm64", "windows-x64", "all")) {
    include(":quic-quiche-natives:$host")
}
include(":trace")
include(":address")
include(":outcome")
include(":file-path")
include(":sans-io")
include(":sans-io-testkit")
include(":sans-io-call")
include(":http-core")
include(":http1")
include(":http1-testkit")
include(":http2-testkit")
include(":http-testkit")
include(":http-tunnel")
include(":http-tunnel-testkit")
include(":http")
include(":api-ksp")
include(":http-ksp")
include(":http-json")
include(":http-okhttp")
include(":http-quic")
include(":http2")
include(":http3")
include(":testkit")
include(":testsuite")
include(":quic-quiche-sim")
include(":quic-quiche-testfixture")
include(":quic-quiche-diag")
include(":webtransport")
include(":webtransport-testkit")
include(":udp")
include(":udp-natives")
for (host in listOf("linux-x64", "linux-arm64", "macos-x64", "macos-arm64", "all")) {
    include(":udp-natives:$host")
}
include(":tcp-natives")
for (host in listOf("linux-x64", "linux-arm64", "macos-x64", "macos-arm64", "all")) {
    include(":tcp-natives:$host")
}
include(":tcp")
// The thin JS/TS slice probe (never published): @JsExport facade over :tcp + :http for Node.
include(":js-slice")
// Never published: the library's Node code run from an ES-module build and a CommonJS build (js-check/).
include(":js-check-esm")
project(":js-check-esm").projectDir = file("js-check/esm")
include(":js-check-cjs")
project(":js-check-cjs").projectDir = file("js-check/cjs")
include(":tcp-testkit")
include(":socket-bom")
include(":io")
include(":io-loop")
include(":io-loop-testkit")
include(":file")
include(":io-testkit")
include(":quic-trace-tools")
include(":hprof-suspended")
project(":hprof-suspended").projectDir = file("tools/hprof-suspended")
// Compiles every Kotlin sample in the guide and the READMEs against the public modules. Never published.
include(":docs-samples")
project(":docs-samples").projectDir = file("tools/docs-samples")
// Hand-driven iOS handoff probe (not published, not in CI). See ios-probe/build.gradle.kts.
include(":ios-probe")
// Benchmarks: never published, never on a production or test classpath. Each module's build file says what it measures.
include(":benchmark-jvm")
project(":benchmark-jvm").projectDir = file("benchmarks/jvm")
include(":benchmark-soak")
project(":benchmark-soak").projectDir = file("benchmarks/soak")
include(":benchmark-native")
project(":benchmark-native").projectDir = file("benchmarks/native")
include(":benchmark-file")
project(":benchmark-file").projectDir = file("benchmarks/file")
// The One Billion Row Challenge over :file; its solver is compiled from a checkout of DitchOoM/buffer (benchmarks/onebrc/build.gradle.kts).
if (providers.gradleProperty("bufferCheckout").isPresent) {
    include(":benchmark-onebrc")
    project(":benchmark-onebrc").projectDir = file("benchmarks/onebrc")
}
include(":benchmark-android")
project(":benchmark-android").projectDir = file("benchmarks/android-micro")
include(":benchmark-android-app")
project(":benchmark-android-app").projectDir = file("benchmarks/android-app")
include(":benchmark-baselineprofile")
project(":benchmark-baselineprofile").projectDir = file("benchmarks/baselineprofile")

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
    id("com.gradle.develocity") version ("4.3")
}
develocity {
    buildScan {
        uploadInBackground.set(System.getenv("CI") != null)
        publishing.onlyIf { System.getenv("CI") != null }
        termsOfUseUrl.set("https://gradle.com/help/legal-terms-of-use")
        termsOfUseAgree.set("yes")
    }
}

// Gradle's `latest.release` picks the highest version whose status is "release", and Maven Central has no notion of a
// prerelease, so the status in the published Gradle Module Metadata is what keeps an alpha from being anyone's
// default. Gradle writes "release" for every non-SNAPSHOT Maven publication and ignores `project.status`
// (gradle/gradle#12600), so a prerelease's metadata is rewritten to "milestone" right after it is generated, before
// signing. A release (plain x.y.z) is untouched.
gradle.afterProject {
    if (Regex("""-(alpha|beta|rc)""", RegexOption.IGNORE_CASE).containsMatchIn(version.toString())) {
        tasks.withType(org.gradle.api.publish.tasks.GenerateModuleMetadata::class.java).configureEach {
            doLast {
                val metadata = outputFile.get().asFile
                val rewritten = metadata.readText().replace("\"org.gradle.status\": \"release\"", "\"org.gradle.status\": \"milestone\"")
                check(rewritten != metadata.readText()) { "no release status to rewrite in $metadata" }
                metadata.writeText(rewritten)
            }
        }
    }
}

// -Psocket.skipNativeMetadata=true: a Kotlin/Native link-and-test invocation never needs the intermediate-source-set
// metadata of the project graph, but `:http3:kspCommonMainKotlinMetadata` resolves every dependency's metadata
// variant (allMetadataJar), which drags in compile{Native,Apple,Ios,...}MainKotlinMetadata, commonizeCInterop and
// commonizeNativeDistribution of every module, and through them the cinterop of ALL Apple targets (run 47971926143:
// 17 minutes of a 49-minute iOS-simulator link). KSP reads only the commonMain klibs, so those tasks are excluded by
// name. Opt-in and never set by a release or publishing flow, whose metadata jars need these tasks.
if (providers.gradleProperty("socket.skipNativeMetadata").orNull == "true") {
    val skipped =
        listOf(
            "compileNativeMainKotlinMetadata",
            "compileAppleMainKotlinMetadata",
            "compileIosMainKotlinMetadata",
            "compileTvosMainKotlinMetadata",
            "compileWatchosMainKotlinMetadata",
            "compileQuicheNativeMainKotlinMetadata",
            "compileQuicheAppleMainKotlinMetadata",
            "compileUnsupportedAppleMainKotlinMetadata",
            "commonizeCInterop",
            "commonizeNativeDistribution",
        )
    gradle.startParameter.setExcludedTaskNames(gradle.startParameter.excludedTaskNames + skipped)
}
// Java-from-Kotlin probe (not published): a plain Java 17 program over the TCP and HTTP calls, and a named-module consumer app on the module path.
include(":java-probe")
project(":java-probe").projectDir = file("tools/java-probe")
