import com.ditchoom.conventions.LayerGroup

plugins {
    // No version: the Kotlin Gradle plugin jar is already on the build classpath (root applies the multiplatform plugin).
    id("org.jetbrains.kotlin.jvm")
    alias(libs.plugins.ktlint)
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Support)

// :hprof-suspended — a CI tool, never published and no published module's dependency. A failed instrumented test on an
// Android device dumps its heap (testkit's TestFlights); after the lane pulls it, this tool lists every coroutine
// suspended in that heap, frame by frame with file:line, beside the dump as `<method>.suspended.txt`. A heap holds each
// continuation's state-machine label but not its class's @DebugMetadata, which maps a label to a line: that is read from
// the test APK's dex (or, for a JVM heap, from class files).
//
//   ./gradlew :hprof-suspended:analyzeHeapDumps -PheapDir=core-flight -PheapClasses=<apk or jar or class dir>[,...]

repositories {
    google()
    mavenCentral()
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    implementation(libs.shark.graph)
    implementation(libs.dexlib2)
    testImplementation(kotlin("test"))
    testImplementation(project(":testkit"))
    testImplementation(libs.kotlinx.coroutines.core)
    // D8, to dex a fixture class the way the test APK is dexed.
    testImplementation(libs.r8)
}

tasks.test {
    useJUnitPlatform()
    // A JVM heap dump of the test process is the analyzer's input: room for the dump and Shark's index of it.
    maxHeapSize = "1g"
}

tasks.register<JavaExec>("analyzeHeapDumps") {
    group = "verification"
    description = "Writes <method>.suspended.txt beside every .hprof under -PheapDir and names it in the directory's manifest."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.ditchoom.tools.heap.MainKt")
    workingDir = rootDir
    val heapDir = providers.gradleProperty("heapDir")
    val heapClasses = providers.gradleProperty("heapClasses")
    argumentProviders.add {
        listOf(heapDir.get()) + heapClasses.getOrElse("").split(',').filter { it.isNotEmpty() }
    }
}
