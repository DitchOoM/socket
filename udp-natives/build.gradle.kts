import com.vanniktech.maven.publish.JavaLibrary
import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.MavenPublishBaseExtension
import com.vanniktech.maven.publish.SourcesJar
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.security.MessageDigest

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    signing
}

// :udp-natives is the datagram engine's native library, libditchoom_qnet (src/qnet): the readiness poller (kqueue on Darwin,
// epoll on Linux and Android) and the UDP socket calls (sendmmsg/recvmmsg, GSO/GRO, DF, PKTINFO, sendmsg_x). It is a library
// of its own that links neither quiche nor BoringSSL.
//
//   * this module: the JNI and FFM bindings (JniQnet, FfmQnet), the load that checks them (QnetLibrary), the C sources and
//     the tasks that build the library for this host and for every Android ABI;
//   * :udp-natives:<host>: the host's library as META-INF/native/<host>/, one artifact per host so an app ships the hosts it
//     runs on (Windows has none: it runs the JDK stack); :udp-natives:all brings every one. Nothing compiles there.
//
// Kotlin/Native compiles the same C into one klib, the Qnet cinterop of :udp, which :quic-quiche imports.

val isMacOS = org.jetbrains.kotlin.konan.target.HostManager.hostIsMac
val isLinux = System.getProperty("os.name") == "Linux"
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
        // The FFM binding, compiled against JDK 21's API and shipped in the multi-release jar under META-INF/versions/21.
        compilations.create("java21") {
            compilerOptions.configure { jvmTarget.set(JvmTarget.JVM_21) }
            // A friend path, not associateWith: that would depend on the jvm jar, which packs this compilation's own output
            // (the multi-release jar), a task cycle. Through the task's property, as a free compiler argument is a cache input.
            compileTaskProvider.configure {
                (this as org.jetbrains.kotlin.gradle.tasks.KotlinCompile).friendPaths.from(
                    this@jvm
                        .compilations
                        .getByName("main")
                        .output.classesDirs,
                )
            }
            defaultSourceSet {
                kotlin.srcDir("src/jvm21Main/kotlin")
                dependencies {
                    implementation(
                        this@jvm
                            .compilations
                            .getByName("main")
                            .output.classesDirs,
                    )
                }
            }
        }
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        // The JVM and Android share the JNI binding and the load.
        val commonJvmMain by creating { dependsOn(commonMain.get()) }
        jvmMain.get().dependsOn(commonJvmMain)
        androidMain.get().dependsOn(commonJvmMain)

        val commonJvmTest by creating {
            dependsOn(commonTest.get())
            dependencies { implementation(kotlin("test")) }
        }
        jvmTest.get().dependsOn(commonJvmTest)
        jvmTest.dependencies { implementation(kotlin("test")) }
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
        consumerProguardFiles("consumer-rules.pro")
    }
    namespace = "com.ditchoom.udp.natives"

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

// --- libditchoom_qnet for this host (JVM, desktop macOS / Linux) ---
// The task has no dependency on a cargo build, and its output is current when the marker named for the digest of its
// sources is there: a marker keyed on content, not on an mtime, which an artifact round trip rewrites.
// The library lands in libs/qnet/<os>-<arch>/lib/, the directory CI's native caches save and restore.
fun createBuildQnetTask(
    os: String,
    arch: String,
): TaskProvider<Task> {
    val outputDir = projectDir.resolve("libs/qnet/$os-$arch/lib")
    val libExt = if (os == "macos") "dylib" else "so"
    val outputLib = outputDir.resolve("libditchoom_qnet.$libExt")
    val qnetDir = projectDir.resolve("src/qnet")
    val qnetSources = fileTree(qnetDir) { exclude("test/**") }

    return tasks.register("buildQnet${os.replaceFirstChar { it.uppercase() }}${arch.replaceFirstChar { it.uppercase() }}") {
        group = "build"
        description = "Build libditchoom_qnet (the network I/O library) for $os-$arch"
        inputs.files(qnetSources)
        outputs.file(outputLib)

        // The digest of every source and of the link line's platform, named by the marker beside the library.
        fun digest(): String {
            val md = MessageDigest.getInstance("SHA-256")
            md.update("$os-$arch\n".toByteArray())
            for (f in qnetSources.files.sortedBy { it.relativeTo(qnetDir).path }) {
                md.update("${f.relativeTo(qnetDir).path}\n".toByteArray())
                md.update(f.readBytes())
            }
            return md.digest().joinToString("") { "%02x".format(it) }.take(16)
        }
        onlyIf { !outputLib.isFile || !outputDir.resolve(".qnet-built-${digest()}").exists() }

        doLast {
            val javaHome =
                System.getenv("JAVA_HOME") ?: org.gradle.internal.jvm.Jvm
                    .current()
                    .javaHome.absolutePath
            val jdkIncludeOs = if (os == "macos") "darwin" else "linux"
            val source = qnetDir.resolve("qnet_jni.c")
            outputDir.mkdirs()
            val command =
                if (os == "macos") {
                    listOf(
                        "clang",
                        "-dynamiclib",
                        // Explicit, so either arch builds on either host (see the JNI shim's task).
                        "-arch",
                        if (arch == "x64") "x86_64" else "arm64",
                        "-O2",
                        "-fno-omit-frame-pointer",
                        "-Wall",
                        "-o",
                        outputLib.absolutePath,
                        source.absolutePath,
                        "-I$javaHome/include",
                        "-I$javaHome/include/$jdkIncludeOs",
                        "-Wl,-install_name,@rpath/${outputLib.name}",
                    )
                } else {
                    val hostArch = if (System.getProperty("os.arch") == "aarch64") "arm64" else "x64"
                    val cc =
                        if (arch == hostArch) {
                            "cc"
                        } else if (arch == "arm64") {
                            "aarch64-linux-gnu-gcc"
                        } else {
                            "x86_64-linux-gnu-gcc"
                        }
                    listOf(
                        cc,
                        "-shared",
                        "-fPIC",
                        "-O2",
                        "-fno-omit-frame-pointer",
                        "-Wall",
                        "-o",
                        outputLib.absolutePath,
                        source.absolutePath,
                        "-I$javaHome/include",
                        "-I$javaHome/include/$jdkIncludeOs",
                        "-lm",
                        "-ldl",
                        "-lpthread",
                        "-Wl,--no-undefined",
                    )
                }
            logger.lifecycle("Compiling ${outputLib.name} for $os-$arch...")
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            process.inputStream.bufferedReader().forEachLine { logger.lifecycle(it) }
            val result = process.waitFor()
            if (result != 0) throw GradleException("${outputLib.name} compilation failed for $os-$arch (exit $result)")
            // --strip-debug (NOT --strip-all): keep the .symtab names, as the JNI shim does, so a crash names qn_* frames.
            val strip =
                if (os ==
                    "macos"
                ) {
                    listOf("strip", "-x", outputLib.absolutePath)
                } else {
                    listOf("strip", "--strip-debug", outputLib.absolutePath)
                }
            ProcessBuilder(strip).inheritIO().start().waitFor()
            outputDir.listFiles { f -> f.name.startsWith(".qnet-built-") }?.forEach { it.delete() }
            outputDir.resolve(".qnet-built-${digest()}").writeText("libditchoom_qnet $os-$arch built on ${System.currentTimeMillis()}")
            logger.lifecycle("libditchoom_qnet built successfully ($os-$arch, ${outputLib.length() / 1024}KB)")
        }
    }
}

val qnetMacosX64 = if (isMacOS) createBuildQnetTask("macos", "x64") else null
val qnetMacosArm64 = if (isMacOS) createBuildQnetTask("macos", "arm64") else null
val qnetLinuxX64 = if (isLinux) createBuildQnetTask("linux", "x64") else null
val qnetLinuxArm64 = if (isLinux) createBuildQnetTask("linux", "arm64") else null

val hostQnetArch = if (System.getProperty("os.arch") == "aarch64") "arm64" else "x64"
val hostQnetTask: TaskProvider<Task>? =
    when {
        isMacOS -> if (hostQnetArch == "arm64") qnetMacosArm64 else qnetMacosX64
        isLinux -> if (hostQnetArch == "arm64") qnetLinuxArm64 else qnetLinuxX64
        else -> null
    }

tasks.register("prepareQnetNativeLib") {
    group = "build"
    description = "Build libditchoom_qnet for the current host OS/arch"
    hostQnetTask?.let { dependsOn(it) }
}

// Every macOS qnet the host artifacts publish, for both arches, whatever the host's own.
if (isMacOS) {
    tasks.register("buildPublishedMacosQnetNatives") {
        group = "build"
        description = "Build libditchoom_qnet for macos-arm64 and macos-x64 (the published macOS natives)"
        dependsOn(qnetMacosArm64!!, qnetMacosX64!!)
    }
}

// The fault library of the load-check tests: the same C, built with QN_JNI_TEST_FAULTS, which lets QN_JNI_FAULT bind a native
// the Kotlin class does not declare (name) or one with a descriptor it does not have (signature). Never shipped.
val qnetFaultLibrary =
    tasks.register("buildQnetFaultLibrary") {
        group = "verification"
        description = "Build the library that binds a native the Kotlin class does not declare, for the load-check tests"
        onlyIf { isMacOS || isLinux }
        val qnetDir = projectDir.resolve("src/qnet")
        val library = layout.buildDirectory.file("qnet-faults/libditchoom_qnet_faults.${if (isMacOS) "dylib" else "so"}")
        inputs.files(fileTree(qnetDir) { exclude("test/**") })
        outputs.file(library)
        doLast {
            val javaHome =
                System.getenv("JAVA_HOME") ?: org.gradle.internal.jvm.Jvm
                    .current()
                    .javaHome.absolutePath
            val out = library.get().asFile
            out.parentFile.mkdirs()
            val command =
                if (isMacOS) {
                    listOf("clang", "-dynamiclib", "-O1", "-Wall", "-DQN_JNI_TEST_FAULTS")
                } else {
                    listOf("cc", "-shared", "-fPIC", "-O1", "-Wall", "-DQN_JNI_TEST_FAULTS")
                } +
                    listOf(
                        "-o",
                        out.absolutePath,
                        qnetDir.resolve("qnet_jni.c").absolutePath,
                        "-I$javaHome/include",
                        "-I$javaHome/include/${if (isMacOS) "darwin" else "linux"}",
                    ) + (if (isMacOS) emptyList() else listOf("-lm", "-ldl", "-lpthread"))
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            process.inputStream.bufferedReader().forEachLine { logger.lifecycle(it) }
            if (process.waitFor() != 0) throw GradleException("the qnet fault library did not compile")
        }
    }

val qnetSelftest =
    tasks.register("qnetSelftest") {
        group = "verification"
        description = "Compile and run qnet's C selftest on this host's kernel"
        onlyIf { isMacOS || isLinux }
        val qnetDir = projectDir.resolve("src/qnet")
        val binary = layout.buildDirectory.file("qnet/qnet_selftest")
        inputs.files(fileTree(qnetDir))
        outputs.file(binary)
        doLast {
            val out = binary.get().asFile
            out.parentFile.mkdirs()

            fun run(vararg command: String) {
                val process = ProcessBuilder(*command).redirectErrorStream(true).start()
                process.inputStream.bufferedReader().forEachLine { logger.lifecycle(it) }
                if (process.waitFor() != 0) throw GradleException("qnet selftest failed: ${command.joinToString(" ")}")
            }
            run("cc", "-O1", "-Wall", "-o", out.absolutePath, qnetDir.resolve("test/qnet_selftest.c").absolutePath)
            run(out.absolutePath)
        }
    }

// This host's libditchoom_qnet as META-INF/native/<host>/ resources, for any test or jar that loads it from the classpath.
// -PquicEchoAllArches also builds, and stages, the other arch of the host OS (the multi-arch quic-echo image).
val stagedQnetResourcesDir = layout.buildDirectory.dir("generated-native-resources/jvmMain")
val quicEchoAllArches = providers.gradleProperty("quicEchoAllArches").orNull == "true"
val stagedQnetPlatforms =
    (listOf("linux").filter { isLinux } + listOf("macos").filter { isMacOS })
        .flatMap { os -> if (quicEchoAllArches) listOf("$os-x64", "$os-arm64") else listOf("$os-$hostQnetArch") }

tasks.register<Copy>("stageQnetNativeResources") {
    group = "build"
    description = "Copy the built libditchoom_qnet into META-INF/native/<platform>/ resources"
    into(stagedQnetResourcesDir)
    for (platform in stagedQnetPlatforms) {
        val ext = if (platform.startsWith("macos")) "dylib" else "so"
        into("META-INF/native/$platform") {
            from(projectDir.resolve("libs/qnet/$platform/lib")) { include("libditchoom_qnet.$ext") }
        }
    }
    dependsOn("prepareQnetNativeLib")
    if (quicEchoAllArches) {
        qnetLinuxX64?.let { dependsOn(it) }
        qnetLinuxArm64?.let { dependsOn(it) }
        qnetMacosX64?.let { dependsOn(it) }
        qnetMacosArm64?.let { dependsOn(it) }
    }
    val staged = stagedQnetResourcesDir
    val expected = stagedQnetPlatforms.map { "META-INF/native/$it/libditchoom_qnet.${if (it.startsWith("macos")) "dylib" else "so"}" }
    doLast {
        val missing =
            expected.filterNot {
                staged
                    .get()
                    .file(it)
                    .asFile.isFile
            }
        if (missing.isNotEmpty()) {
            throw GradleException("stageQnetNativeResources staged no ${missing.joinToString()}: the qnet build produced nothing")
        }
    }
}

// --- libditchoom_qnet for Android: one library per ABI, into the jniLibs the AAR packages ---
val androidNdkDir: File? by lazy {
    val envNdk = System.getenv("ANDROID_NDK_HOME")
    if (envNdk != null && File(envNdk).exists()) return@lazy File(envNdk)
    val sdkRoot = System.getenv("ANDROID_SDK_ROOT") ?: System.getenv("ANDROID_HOME")
    if (sdkRoot != null) {
        val ndkDir = File(sdkRoot, "ndk")
        if (ndkDir.exists()) return@lazy ndkDir.listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.name }
    }
    val homeNdk = File(System.getProperty("user.home"), "Android/ndk")
    if (homeNdk.exists()) return@lazy homeNdk.listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.name }
    null
}

data class AndroidAbi(
    val abi: String,
    val ndkClangPrefix: String,
)

val allAndroidAbis =
    listOf(
        AndroidAbi("arm64-v8a", "aarch64-linux-android24"),
        AndroidAbi("armeabi-v7a", "armv7a-linux-androideabi24"),
        AndroidAbi("x86_64", "x86_64-linux-android24"),
    )

// `-PquicheAndroidAbis=x86_64` (comma-separated) builds, and so packages, only the named ABIs; the property is the one
// :quic-quiche's own Android libraries read, so a lane names its ABI once. Unset builds all of them.
val androidAbis =
    providers
        .gradleProperty("quicheAndroidAbis")
        .map { requested ->
            val names = requested.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val unknown = names - allAndroidAbis.map { it.abi }.toSet()
            require(names.isNotEmpty() && unknown.isEmpty()) {
                "quicheAndroidAbis=$requested: unknown ABI $unknown; choose from ${allAndroidAbis.map { it.abi }}"
            }
            allAndroidAbis.filter { it.abi in names }
        }.getOrElse(allAndroidAbis)

// `-PqnetAndroidNativesPrebuilt=true`: the libraries were restored (a cache, an artifact), so the tasks only check that their
// outputs are there. Not `quicheAndroidNativesPrebuilt`, which a quiche cache hit sets: qnet has no cargo build under it, so
// CI builds it every run, in seconds, and never caches it.
val androidNativesPrebuilt =
    providers.gradleProperty("qnetAndroidNativesPrebuilt").map(String::toBooleanStrict).getOrElse(false)

fun createBuildAndroidQnetTask(abi: AndroidAbi): TaskProvider<Task>? {
    val ndk = androidNdkDir ?: return null
    val outputDir = projectDir.resolve("src/androidMain/jniLibs/${abi.abi}")
    val qnetLib = outputDir.resolve("libditchoom_qnet.so")

    return tasks.register("buildAndroidQnet${abi.abi.replace("-", "").replaceFirstChar { it.uppercase() }}") {
        group = "build"
        description = "Build libditchoom_qnet for Android ${abi.abi}"
        // Gradle's content-hashed up-to-date check rebuilds whenever a source changes: no version-keyed marker, which
        // survives a source edit and ships a stale library.
        inputs.files(fileTree(projectDir.resolve("src/qnet")) { exclude("test/**") })
        outputs.file(qnetLib)

        doLast {
            if (androidNativesPrebuilt) {
                if (!(qnetLib.isFile && qnetLib.length() > 0)) {
                    throw GradleException(
                        "qnetAndroidNativesPrebuilt=true but the ${abi.abi} qnet library is missing: $qnetLib. " +
                            "The cache restore did not produce it; build without the property.",
                    )
                }
                logger.lifecycle("Android ${abi.abi} qnet restored from cache: ${qnetLib.absolutePath}")
                return@doLast
            }
            val ndkHost = if (org.jetbrains.kotlin.konan.target.HostManager.hostIsMac) "darwin-x86_64" else "linux-x86_64"
            val ndkToolchain = ndk.resolve("toolchains/llvm/prebuilt/$ndkHost")
            val ndkClang = ndkToolchain.resolve("bin/${abi.ndkClangPrefix}-clang")
            val llvmStrip = ndkToolchain.resolve("bin/llvm-strip")
            val javaHome =
                System.getenv("JAVA_HOME") ?: org.gradle.internal.jvm.Jvm
                    .current()
                    .javaHome.absolutePath
            outputDir.mkdirs()
            logger.lifecycle("Compiling libditchoom_qnet for ${abi.abi}...")
            val result =
                ProcessBuilder(
                    ndkClang.absolutePath,
                    "-shared",
                    "-fPIC",
                    "-Wall",
                    "-o",
                    qnetLib.absolutePath,
                    projectDir.resolve("src/qnet/qnet_jni.c").absolutePath,
                    "-I$javaHome/include",
                    // jni_md.h lives in a host-platform-specific subdir of $JAVA_HOME/include; the NDK has no jni.h.
                    "-I$javaHome/include/${if (org.gradle.internal.os.OperatingSystem
                            .current()
                            .isMacOsX
                    ) {
                        "darwin"
                    } else {
                        "linux"
                    }}",
                    "-lm",
                    "-ldl",
                    "-Wl,--no-undefined",
                ).redirectErrorStream(true)
                    .start()
                    .also { it.inputStream.bufferedReader().forEachLine { line -> logger.lifecycle(line) } }
                    .waitFor()
            if (result != 0) throw GradleException("libditchoom_qnet compilation failed for ${abi.abi}")
            ProcessBuilder(llvmStrip.absolutePath, "--strip-all", qnetLib.absolutePath).start().waitFor()
            logger.lifecycle("Built: ${qnetLib.absolutePath} (${qnetLib.length() / 1024}KB)")
        }
    }
}

val androidQnetTasks = androidAbis.mapNotNull { createBuildAndroidQnetTask(it) }

if (androidQnetTasks.isNotEmpty()) {
    tasks.register("buildAndroidQnetLibs") {
        group = "build"
        description = "Build libditchoom_qnet for every Android ABI"
        dependsOn(androidQnetTasks)
    }
    // Gradle's jniLib-folder merge reads src/androidMain/jniLibs/<abi>/ and so depends on its producers.
    afterEvaluate {
        tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }.configureEach { dependsOn(androidQnetTasks) }
    }
}

// --- JVM tests and the multi-release jar ---
afterEvaluate {
    tasks.named<Test>("jvmTest").configure {
        // qnet's C selftest proves this host's kernel batching before any Kotlin runs on it.
        dependsOn(qnetSelftest, "stageQnetNativeResources", qnetFaultLibrary)
        classpath += files(stagedQnetResourcesDir)
        systemProperty(
            "qnet.faultLibrary",
            qnetFaultLibrary
                .get()
                .outputs.files.singleFile.absolutePath,
        )
        jvmArgs("--enable-native-access=ALL-UNNAMED")
        // The FFM binding's classes are JDK 21 bytecode: on a launcher older than that the tests that need them stand aside.
        providers.gradleProperty("jvmTestLauncher").orNull?.let { version ->
            javaLauncher.set(
                project.extensions.getByType<JavaToolchainService>().launcherFor {
                    languageVersion.set(JavaLanguageVersion.of(version.toInt()))
                },
            )
        }
        if (javaLauncher
                .get()
                .metadata.languageVersion
                .asInt() < 21
        ) {
            jvmArgs = jvmArgs.orEmpty().filterNot { it.contains("enable-native-access") }
        }
    }
    tasks.named<Jar>("jvmJar") {
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        exclude("META-INF/native/**")
        // Multi-release JAR: JDK 21+ gets the FFM binding
        manifest { attributes("Multi-Release" to "true") }
        into("META-INF/versions/21") {
            from(
                kotlin
                    .jvm()
                    .compilations["java21"]
                    .output.allOutputs,
            )
        }
    }
}

// The FFM binding on the test classpath, as quic-quiche's tests do: the java21 output ahead of nothing it shadows.
kotlin
    .jvm()
    .compilations
    .getByName("test") {
        val java21Output =
            kotlin
                .jvm()
                .compilations["java21"]
                .output.classesDirs
        compileDependencyFiles += java21Output
        runtimeDependencyFiles += java21Output
    }

// --- The host artifacts: udp-natives-<host>, one per host, and udp-natives-all ---
val udpNatives = project
val hosts = listOf("linux-x64", "linux-arm64", "macos-x64", "macos-arm64")
val thisHost = (if (isMacOS) "macos" else "linux") + (if (System.getProperty("os.arch") == "aarch64") "-arm64" else "-x64")

subprojects {
    apply(plugin = "java-library")
    apply(plugin = "com.vanniktech.maven.publish")
    apply(plugin = "signing")

    repositories { mavenCentral() }

    group = property("publishedGroupId").toString()
    version = rootProject.version

    val artifact = property("artifactName").toString()
    extensions.configure<BasePluginExtension> { archivesName.set(artifact) }
    extensions.configure<JavaPluginExtension> {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    val signingInMemoryKey = findProperty("signingInMemoryKey")
    val signingInMemoryKeyPassword = findProperty("signingInMemoryKeyPassword")
    val shouldSignAndPublish = isMainBranchGithub && signingInMemoryKey is String && signingInMemoryKeyPassword is String
    if (shouldSignAndPublish) {
        extensions.configure<SigningExtension> {
            useInMemoryPgpKeys(signingInMemoryKey as String, signingInMemoryKeyPassword as String)
        }
    }
    extensions.configure<MavenPublishBaseExtension> {
        // Maven Central requires a sources and a javadoc jar of every artifact; there is nothing to put in them.
        configure(JavaLibrary(javadocJar = JavadocJar.Empty(), sourcesJar = SourcesJar.Sources()))
        if (shouldSignAndPublish) {
            publishToMavenCentral()
            signAllPublications()
        }
        coordinates(group.toString(), artifact, version.toString())
        pom {
            name.set(property("libraryName").toString())
            description.set(property("libraryDescription").toString())
            url.set(property("siteUrl").toString())
            licenses {
                license {
                    name.set(property("licenseName").toString())
                    url.set(property("licenseUrl").toString())
                }
            }
            developers {
                developer {
                    id.set(property("developerId").toString())
                    name.set(property("developerName").toString())
                    email.set(property("developerEmail").toString())
                }
            }
            organization { name.set(property("developerOrg").toString()) }
            scm {
                connection.set(property("gitUrl").toString())
                developerConnection.set(property("gitUrl").toString())
                url.set(property("siteUrl").toString())
            }
        }
    }
}

for (host in hosts) {
    project(":udp-natives:$host") {
        val libDir = udpNatives.projectDir.resolve("libs/qnet/$host/lib")
        val libraries = property("natives").toString().split(',').map(libDir::resolve)
        tasks.named<Jar>("jar") {
            into("META-INF/native/$host") { from(libraries) }
            // This machine's own library is built on demand; any other host's is packaged if it is there.
            if (host == thisHost) dependsOn(":udp-natives:prepareQnetNativeLib")
            mustRunAfter(
                udpNatives.tasks.matching { it.name.startsWith("buildQnet") },
            )
        }
        tasks.withType<AbstractPublishToMaven>().configureEach {
            onlyIf("this machine has the library of $host") { libraries.all { it.isFile } }
        }
    }
}

project(":udp-natives:all") {
    dependencies {
        for (host in hosts) add("runtimeOnly", project(":udp-natives:$host"))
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
}
