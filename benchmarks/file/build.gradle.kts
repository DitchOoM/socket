import com.ditchoom.conventions.LayerGroup
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType

// What :file costs next to the plain system calls and to what people use today: java.nio, Okio, Node's fs, Rust's tokio. One command,
//
//   ./gradlew :benchmark-file:fileCompare [-PcompareArgs="dir=<directory on the drive to measure> minutes=8 rows=<part of a row> busy"]
//
// which builds the contenders this host can run and starts them (FileCompare.kt says what it measures and how). Nothing depends on this
// project and it is never published.
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.ktlint)
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Support)

val hostIsMac = org.jetbrains.kotlin.konan.target.HostManager.hostIsMac
val hostIsLinux = org.jetbrains.kotlin.konan.target.HostManager.hostIsLinux
val appleTargets = hostIsMac && providers.gradleProperty("appleTargets").map(String::toBooleanStrict).getOrElse(true)
val linuxTargets = hostIsLinux && providers.gradleProperty("linuxTargets").map(String::toBooleanStrict).getOrElse(true)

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
    jvm()
    js {
        nodejs()
        binaries.executable()
    }

    fun KotlinNativeTarget.contenders() {
        compilations.getByName("main").cinterops.create("FileBench") {
            defFile(project.file("src/nativeInterop/cinterop/FileBench.def"))
        }
        compilations.getByName("main").cinterops.create("SocketPeer") {
            defFile(project.file("src/nativeInterop/cinterop/SocketPeer.def"))
        }
        binaries.executable(listOf(NativeBuildType.RELEASE)) {
            entryPoint = "com.ditchoom.benchmark.file.main"
            baseName = "file-compare"
        }
    }
    if (appleTargets) macosArm64 { contenders() }
    if (linuxTargets) linuxX64 { contenders() }
    applyDefaultHierarchyTemplate()

    sourceSets {
        all {
            languageSettings.optIn("com.ditchoom.io.ExperimentalIoApi")
            languageSettings.optIn("com.ditchoom.io.InternalIoApi")
        }
        commonMain.dependencies {
            implementation(project(":file"))
            implementation(libs.buffer)
            implementation(libs.kotlinx.coroutines.core)
        }
        jvmMain {
            // QuietMachine: the same look at the machine as :benchmark-jvm's.
            kotlin.srcDir("../shared")
            dependencies { implementation("com.squareup.okio:okio-jvm:${providers.gradleProperty("okioCompareVersion").get()}") }
        }
        // A file over a socket and back.
        nativeMain.dependencies { implementation(project(":tcp")) }
        if (linuxTargets) {
            // The ring candidates run on the process's own loop.
            named("linuxMain") { dependencies { implementation(project(":io-loop")) } }
        }
    }
}

ktlint {
    filter { exclude { it.file.path.contains("/build/") } }
}

val cargo = listOf("${System.getProperty("user.home")}/.cargo/bin/cargo", "/opt/homebrew/bin/cargo").firstOrNull { File(it).exists() }
val buildTokioContender =
    tasks.register<Exec>("buildTokioContender") {
        description = "The tokio contender, when this machine has cargo."
        onlyIf { cargo != null }
        commandLine(cargo.orEmpty(), "build", "--release", "--manifest-path", file("rust/Cargo.toml").path)
        args(
            "--target-dir",
            layout.buildDirectory
                .dir("rust")
                .get()
                .asFile.path,
        )
    }

tasks.register<JavaExec>("fileCompare") {
    description = "Latency, CPU and allocation of :file against the system calls, java.nio, Okio, Node and tokio, interleaved."
    group = "benchmark"
    val main = kotlin.jvm().compilations.getByName("main")
    classpath = main.output.allOutputs + main.runtimeDependencyFiles!!
    mainClass.set("com.ditchoom.benchmark.file.FileCompare")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
    args(
        providers
            .gradleProperty("compareArgs")
            .getOrElse("")
            .split(' ')
            .filter { it.isNotBlank() },
    )
    val out = layout.buildDirectory.get().asFile
    systemProperty("compare.dir", out.path)
    if (appleTargets || linuxTargets) {
        val target = if (appleTargets) "macosArm64" else "linuxX64"
        dependsOn("linkReleaseExecutable${target.replaceFirstChar { it.uppercase() }}")
        systemProperty("compare.child.native", "$out/bin/$target/releaseExecutable/file-compare.kexe")
    }
    dependsOn("jsProductionExecutableCompileSync")
    systemProperty(
        "compare.child.node",
        "node\n${rootProject.layout.buildDirectory.get().asFile}/js/packages/${rootProject.name}-benchmark-file/kotlin/${rootProject.name}-benchmark-file.js",
    )
    if (cargo != null) {
        dependsOn(buildTokioContender)
        systemProperty("compare.child.rust", "$out/rust/release/file-compare-tokio")
    }
    outputs.upToDateWhen { false }
}
