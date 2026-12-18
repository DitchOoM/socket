
// The artifacts of a JVM natives module, written once: `<module>-<host>` per host (the host's library as META-INF/native/<host>/
// resources), `<module>-all` (every host, runtimeOnly), and the module's own publishing. Applied by :udp-natives and :tcp-natives,
// each after it sets what only it knows, as extra properties of its project:
//
//   nativesLibRoot         the directory that holds <host>/lib/ with the host's built libraries
//   nativesPrepareTask     the path of the task that builds this machine's library on demand
//   nativesBuildTaskPrefix the prefix of the module's per-platform build tasks, which a packaging task goes after
//   nativesLibName         the library's name stem: lib<name>.dylib / .so
//   nativesSourceDir       the C sources (the build's inputs; `test/` under it is not one)
//   nativesJniSource       the one C file that is compiled (it includes the others)
//   nativesTaskStem        the stem of the build tasks: build<Stem><Os><Arch>, prepare<Stem>NativeLib
//   nativesMarker          the prefix of the marker file named for the digest of the sources, beside each library
//
// It also registers the module's host library builds (the C compile for this machine's OS, both arches) and the prepare task.
//
// The host projects read `artifactName`, `libraryName`, `libraryDescription` and `natives` from their own gradle.properties.

val isMacOS = System.getProperty("os.name").startsWith("Mac")
val isMainBranchGithub = System.getenv("GITHUB_REF") == "refs/heads/main"
val nativesLibRoot = extra["nativesLibRoot"] as File
val nativesPrepareTask = extra["nativesPrepareTask"] as String
val nativesBuildTaskPrefix = extra["nativesBuildTaskPrefix"] as String
val nativesLibName = extra["nativesLibName"] as String
val nativesSourceDir = extra["nativesSourceDir"] as File
val nativesJniSource = extra["nativesJniSource"] as File
val nativesTaskStem = extra["nativesTaskStem"] as String
val nativesMarker = extra["nativesMarker"] as String
val isLinux = System.getProperty("os.name") == "Linux"
val nativesModule = project

// The root build's one place for the publishing plugin's configuration: (project, whether it is a plain JVM artifact, whether it signs).
@Suppress("UNCHECKED_CAST")
val configureNativesPublishing = rootProject.extra["configureNativesPublishing"] as (Project, Boolean, Boolean) -> Unit

// --- The library for this host's OS, both arches ---
// A task has no dependency on a cargo build, and its output is current when the marker named for the digest of its sources is
// there: a marker keyed on content, not on an mtime, which an artifact round trip rewrites.

fun registerPlatformBuild(
    os: String,
    arch: String,
): TaskProvider<Task> {
    val outputDir = nativesLibRoot.resolve("$os-$arch/lib")
    val libExt = if (os == "macos") "dylib" else "so"
    val outputLib = outputDir.resolve("lib$nativesLibName.$libExt")
    val qnetDir = nativesSourceDir
    val qnetSources = fileTree(qnetDir) { exclude("test/**") }

    return nativesModule.tasks.register("build$nativesTaskStem${os.replaceFirstChar { it.uppercase() }}${arch.replaceFirstChar { it.uppercase() }}") {
        group = "build"
        description = "Build lib$nativesLibName for $os-$arch"
        inputs.files(qnetSources)
        outputs.file(outputLib)

        // The digest of every source and of the link line's platform, named by the marker beside the library.
        fun digest(): String {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            md.update("$os-$arch\n".toByteArray())
            for (f in qnetSources.files.sortedBy { it.relativeTo(qnetDir).path }) {
                md.update("${f.relativeTo(qnetDir).path}\n".toByteArray())
                md.update(f.readBytes())
            }
            return md.digest().joinToString("") { "%02x".format(it) }.take(16)
        }
        onlyIf { !outputLib.isFile || !outputDir.resolve("$nativesMarker${digest()}").exists() }

        doLast {
            val javaHome =
                System.getenv("JAVA_HOME") ?: org.gradle.internal.jvm.Jvm
                    .current()
                    .javaHome.absolutePath
            val jdkIncludeOs = if (os == "macos") "darwin" else "linux"
            val source = nativesJniSource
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
            outputDir.listFiles { f -> f.name.startsWith("$nativesMarker") }?.forEach { it.delete() }
            outputDir.resolve("$nativesMarker${digest()}").writeText("lib$nativesLibName $os-$arch built on ${System.currentTimeMillis()}")
            logger.lifecycle("lib$nativesLibName built successfully ($os-$arch, ${outputLib.length() / 1024}KB)")
        }
    }
}


if (isMacOS) {
    registerPlatformBuild("macos", "x64")
    registerPlatformBuild("macos", "arm64")
}
if (isLinux) {
    registerPlatformBuild("linux", "x64")
    registerPlatformBuild("linux", "arm64")
}

val hostArchStem = if (System.getProperty("os.arch") == "aarch64") "Arm64" else "X64"
val hostBuildTask: String? =
    when {
        isMacOS -> "build${nativesTaskStem}Macos$hostArchStem"
        isLinux -> "build${nativesTaskStem}Linux$hostArchStem"
        else -> null
    }

tasks.register("prepare${nativesTaskStem}NativeLib") {
    group = "build"
    description = "Build lib$nativesLibName for the current host OS/arch"
    hostBuildTask?.let { dependsOn(it) }
}

// Every macOS library the host artifacts publish, for both arches, whatever the host's own.
if (isMacOS) {
    tasks.register("buildPublishedMacos${nativesTaskStem}Natives") {
        group = "build"
        description = "Build lib$nativesLibName for macos-arm64 and macos-x64 (the published macOS natives)"
        dependsOn("build${nativesTaskStem}MacosArm64", "build${nativesTaskStem}MacosX64")
    }
}

// --- The host artifacts ---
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
    // The publishing plugin's own types are the root build's (a script plugin cannot see them): it configures the host artifact.
    configureNativesPublishing(this, true, shouldSignAndPublish)
}

for (host in hosts) {
    project("${nativesModule.path}:$host") {
        val libDir = nativesLibRoot.resolve("$host/lib")
        val libraries = property("natives").toString().split(',').map(libDir::resolve)
        tasks.named<Jar>("jar") {
            into("META-INF/native/$host") { from(libraries) }
            // This machine's own library is built on demand; any other host's is packaged if it is there.
            if (host == thisHost) dependsOn(nativesPrepareTask)
            mustRunAfter(
                nativesModule.tasks.matching { it.name.startsWith(nativesBuildTaskPrefix) },
            )
        }
        tasks.withType<AbstractPublishToMaven>().configureEach {
            onlyIf("this machine has the library of $host") { libraries.all { it.isFile } }
        }
    }
}

project("${nativesModule.path}:all") {
    dependencies {
        for (host in hosts) add("runtimeOnly", project("${nativesModule.path}:$host"))
    }
}

// --- The module's own publishing: what it publishes besides the host artifacts (the bindings) ---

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
    extensions.configure<SigningExtension> {
        useInMemoryPgpKeys(signingInMemoryKey as String, signingInMemoryKeyPassword as String)
        sign(extensions.getByType<PublishingExtension>().publications)
    }
}

configureNativesPublishing(project, false, shouldSignAndPublish)
