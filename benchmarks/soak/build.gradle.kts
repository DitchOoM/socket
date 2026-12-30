// A long mixed-load run ("soak") of the TCP, TLS and QUIC transports: a server process and a client process on loopback, about 200
// long-lived connections echoing mixed sizes, and churn that ends connections in every way there is. It never publishes and nothing
// depends on it. See SoakClient.kt for what it checks and how a run is started (the `soakClasspath` task writes the class path
// the two programs run from, so a run can use any JDK the classes were built for: they target Java 17).
import com.ditchoom.conventions.LayerGroup

plugins {
    kotlin("jvm")
    alias(libs.plugins.ktlint)
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Support) {
    // Common.kt tracks every buffer a transport holds (TrackingBufferFactory) with the buffer repo test kit; a published kit is Support.
    mayUsePublished("com.ditchoom:buffer-testkit")
}

repositories {
    google()
    mavenCentral()
}

kotlin {
    jvmToolchain(25)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.addAll(
            "-opt-in=com.ditchoom.transport.InternalSocketApi",
            "-opt-in=com.ditchoom.io.InternalIoApi",
            "-opt-in=com.ditchoom.sansio.EngineApi",
            "-opt-in=com.ditchoom.quic.InternalQuicApi",
            "-opt-in=com.ditchoom.trace.InternalTraceApi",
            "-opt-in=com.ditchoom.sansio.ExperimentalSansIoApi",
            "-opt-in=com.ditchoom.buffer.InternalBufferApi",
        )
    }
}

tasks.withType<JavaCompile>().configureEach { options.release.set(17) }

val quicheProject = project(":quic-quiche")
val stagedQuicheNatives =
    files(quicheProject.layout.buildDirectory.dir("generated-native-resources/jvmMain"))
        .builtBy(":quic-quiche:stageQuicheNativeResources")

dependencies {
    implementation(project(":"))
    implementation(project(":tcp"))
    implementation(project(":quic-quiche"))
    implementation(project(":sans-io"))
    implementation(libs.buffer)
    implementation(libs.buffer.pool)
    implementation(libs.kotlinx.coroutines.core)
    implementation("com.ditchoom:buffer-testkit:${providers.gradleProperty("bufferVersion").orElse(libs.versions.buffer).get()}")
    runtimeOnly(stagedQuicheNatives)
    testImplementation(project(":io-testkit"))
    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter.api)
    testRuntimeOnly(libs.junit.jupiter.engine)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test { useJUnitPlatform() }

// The class path both programs run from, one entry a line, and the test certificate directory beside it.
tasks.register("soakClasspath") {
    description = "Writes the run class path to -PsoakOut (default build/soak-classpath.txt)."
    val out = providers.gradleProperty("soakOut").orElse(layout.buildDirectory.file("soak-classpath.txt").map { it.asFile.path })
    val cp = sourceSets.main.map { it.runtimeClasspath }
    dependsOn("classes")
    inputs.files(cp)
    doLast { File(out.get()).writeText(cp.get().files.joinToString("\n") { it.path } + "\n") }
}

ktlint {
    filter {
        exclude { it.file.path.contains("/build/") }
    }
}
