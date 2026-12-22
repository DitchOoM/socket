import com.ditchoom.conventions.LayerExtension
import com.ditchoom.conventions.LayerGroup
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    signing
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Engines)

// :tcp-natives is the TCP connection's native library, libditchoom_tcpnat (src/tcpnat): the socket calls a JVM cannot make on a
// connection's descriptor (the unsent limit TCP_NOTSENT_LOWAT, the kernel's unsent bytes, the round trip). A library of its own: TCP
// and UDP stay split, so a TCP-only application pulls no datagram code, and it is never inside udp-natives.
//
//   * this module: the JNI and FFM bindings (JniTcpNat, FfmTcpNat), the load that checks them (TcpNatLibrary), the C sources and
//     the tasks that build the library for this host;
//   * :tcp-natives:<host>: the host's library as META-INF/native/<host>/, one artifact per host so an app ships the hosts it runs
//     on (Windows has none: it runs the JDK stack); :tcp-natives:all brings every one. Nothing compiles there.
//
// Built, signed, published and loaded like :udp-natives (gradle/natives-artifacts.gradle.kts is the one build for both). Android
// has no library here: its descriptor and socket options are the platform's own (android.system.Os), in :tcp.

val isMacOS = org.jetbrains.kotlin.konan.target.HostManager.hostIsMac
val isLinux = System.getProperty("os.name") == "Linux"

repositories { mavenCentral() }

kotlin {
    jvmToolchain(25)

    jvm {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        // The FFM binding, compiled against JDK 21's API and shipped in the multi-release jar under META-INF/versions/21.
        compilations.create("java21") {
            compilerOptions.configure { jvmTarget.set(JvmTarget.JVM_21) }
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
                    // The Windows message table (WindowsErrnoTable) builds an :io JdkErrnoTable.
                    implementation(project(":io"))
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

    sourceSets {
        all { languageSettings.optIn("com.ditchoom.tcp.natives.InternalTcpNatApi") }
        // The errno table is an :io type: the natives build it, :tcp and :quic-quiche read it.
        jvmMain.dependencies { api(project(":io")) }
        jvmTest.dependencies { implementation(kotlin("test")) }
    }
}

// The library for this host, its build tasks, the host artifacts and this module's own publishing: gradle/natives-artifacts.gradle.kts.
extra["nativesLibRoot"] = projectDir.resolve("libs/tcpnat")
extra["nativesPrepareTask"] = ":tcp-natives:prepareTcpnatNativeLib"
extra["nativesBuildTaskPrefix"] = "buildTcpnat"
extra["nativesLibName"] = "ditchoom_tcpnat"
extra["nativesSourceDir"] = projectDir.resolve("src/tcpnat")
extra["nativesJniSource"] = projectDir.resolve("src/tcpnat/tcpnat_jni.c")
extra["nativesTaskStem"] = "Tcpnat"
extra["nativesMarker"] = ".tcpnat-built-"
apply(from = rootProject.file("gradle/natives-artifacts.gradle.kts"))

// The host artifacts are Engines like their parent. Their build is written once in the script above, which cannot see this plugin's
// types, so the layer declarations are made here.
subprojects { apply(plugin = "com.ditchoom.conventions") }
for (host in listOf("linux-x64", "linux-arm64", "macos-x64", "macos-arm64")) {
    project(":tcp-natives:$host").extensions.getByType<LayerExtension>()(LayerGroup.Engines)
}
project(":tcp-natives:all").extensions.getByType<LayerExtension>()(LayerGroup.Engines) {
    for (host in listOf("linux-x64", "linux-arm64", "macos-x64", "macos-arm64")) {
        // :all brings every host artifact (runtimeOnly), so an application ships all of them with one dependency.
        mayUse(":tcp-natives:$host")
    }
}

// This host's libditchoom_tcpnat as META-INF/native/<host>/ resources, for any test or jar that loads it from the classpath.
val hostArch = if (System.getProperty("os.arch") == "aarch64") "arm64" else "x64"
val stagedResourcesDir = layout.buildDirectory.dir("generated-native-resources/jvmMain")
val stagedPlatform = (if (isMacOS) "macos" else "linux") + "-" + hostArch

tasks.register<Copy>("stageTcpnatNativeResources") {
    group = "build"
    description = "Copy the built libditchoom_tcpnat into META-INF/native/<platform>/ resources"
    into(stagedResourcesDir)
    val ext = if (isMacOS) "dylib" else "so"
    into("META-INF/native/$stagedPlatform") {
        from(projectDir.resolve("libs/tcpnat/$stagedPlatform/lib")) { include("libditchoom_tcpnat.$ext") }
    }
    dependsOn("prepareTcpnatNativeLib")
}

afterEvaluate {
    tasks.named<Test>("jvmTest").configure {
        dependsOn("stageTcpnatNativeResources")
        classpath += files(stagedResourcesDir)
        val java21Classes =
            files(
                kotlin
                    .jvm()
                    .compilations["java21"]
                    .output.classesDirs,
            )
        jvmArgs("--enable-native-access=ALL-UNNAMED")
        providers.gradleProperty("jvmTestLauncher").orNull?.let { version ->
            javaLauncher.set(
                project.extensions.getByType<JavaToolchainService>().launcherFor {
                    languageVersion.set(JavaLanguageVersion.of(version.toInt()))
                },
            )
        }
        // The FFM binding's classes are JDK 21 bytecode, and the flag is unknown before 21.
        if (javaLauncher
                .get()
                .metadata.languageVersion
                .asInt() < 21
        ) {
            jvmArgs = jvmArgs.orEmpty().filterNot { it.contains("enable-native-access") }
            // Not read by this JDK: kept only so the tests compile against it.
            classpath += java21Classes
        } else {
            // The multi-release tier FIRST, as a JDK 21+ reads a multi-release jar: its TcpNatTier shadows the base class's.
            classpath = java21Classes + classpath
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

// The FFM binding on the test classpath: the java21 output beside the base classes.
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

ktlint {
    verbose.set(true)
    outputToConsole.set(true)
    android.set(true)
}
