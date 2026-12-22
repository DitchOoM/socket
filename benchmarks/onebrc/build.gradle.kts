import com.ditchoom.conventions.LayerGroup
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType

// The One Billion Row Challenge as a test bed for :file. The solver, its table and its data are buffer's (:buffer-1brc in DitchOoM/buffer),
// compiled from a checkout of that repository, so there is no second copy here; this module exists only when one is given:
//
//   ./gradlew -PbufferCheckout=<path> :benchmark-onebrc:jvmRun -PonebrcArgs="rows=10000000 dir=<scratch directory>"
//   ./gradlew -PbufferCheckout=<path> :benchmark-onebrc:linkReleaseExecutable<Target>     then   onebrc.kexe rows=... dir=...
//
// What it compares is in OverFiles.kt. Never published, nothing depends on it.
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.ktlint)
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Support)

val solver = file("${providers.gradleProperty("bufferCheckout").get()}/buffer-1brc/src")
val hostIsMac = org.jetbrains.kotlin.konan.target.HostManager.hostIsMac

repositories {
    google()
    mavenCentral()
}

kotlin {
    jvmToolchain(25)
    jvm()

    fun KotlinNativeTarget.program() {
        binaries.executable(listOf(NativeBuildType.RELEASE)) {
            entryPoint = "com.ditchoom.onebrc.over.main"
            baseName = "onebrc"
        }
    }
    if (hostIsMac) macosArm64 { program() } else linuxX64 { program() }
    applyDefaultHierarchyTemplate()

    sourceSets {
        all {
            languageSettings.optIn("com.ditchoom.io.ExperimentalIoApi")
            languageSettings.optIn("com.ditchoom.io.InternalIoApi")
            languageSettings.optIn("kotlin.concurrent.atomics.ExperimentalAtomicApi")
        }
        commonMain {
            kotlin.srcDir("$solver/commonMain/kotlin")
            dependencies {
                implementation(project(":file"))
                implementation(libs.buffer)
                implementation(libs.buffer.text)
                implementation(libs.kotlinx.coroutines.core)
                implementation("androidx.collection:collection:${providers.gradleProperty("androidxCollectionVersion").get()}")
            }
        }
        jvmMain { kotlin.srcDir("$solver/jvmMain/kotlin") }
        nativeMain { kotlin.srcDir("$solver/nativeMain/kotlin") }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

ktlint {
    filter { exclude { !it.file.path.startsWith(projectDir.path) || it.file.path.contains("/build/") } }
}

tasks.register<JavaExec>("jvmRun") {
    description = "The challenge over :file and over a mapping, on the JVM."
    group = "benchmark"
    val main = kotlin.jvm().compilations.getByName("main")
    classpath = main.output.allOutputs + main.runtimeDependencyFiles!!
    mainClass.set("com.ditchoom.onebrc.over.Main_jvmKt")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    args(
        providers
            .gradleProperty("onebrcArgs")
            .getOrElse("")
            .split(' ')
            .filter { it.isNotBlank() },
    )
    outputs.upToDateWhen { false }
}
