// Checkers for our own sources, loaded into the Kotlin compiler by check.init.gradle. NOT published and part of no other build:
// a build that does not name that script never sees them, so a Kotlin update never waits for them.
plugins {
    id("org.jetbrains.kotlin.jvm")
}

val kotlinVersion = gradle.extra["kotlinOfTheRepository"]

kotlin {
    jvmToolchain(25)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        optIn.add("org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi")
    }
}
tasks.withType<JavaCompile>().configureEach { options.release.set(17) }

dependencies {
    compileOnly("org.jetbrains.kotlin:kotlin-compiler-embeddable:$kotlinVersion")
    testImplementation("org.jetbrains.kotlin:kotlin-compiler-embeddable:$kotlinVersion")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:${gradle.extra["coroutinesOfTheRepository"]}")
    testImplementation(kotlin("test"))
    // For the names of theirs that ownership.txt holds.
    testImplementation("com.ditchoom:buffer-jvm:${gradle.extra["bufferOfTheRepository"]}")
    testImplementation("com.ditchoom:buffer-codec-jvm:${gradle.extra["bufferOfTheRepository"]}")
}

// Its name says no version: CI and the Linux box set one for every build.
tasks.jar { archiveFileName.set("ownership.jar") }

tasks.test {
    useJUnitPlatform()
    // The tests load what the builds load: the jar, with its service files.
    val jar = tasks.jar.flatMap { it.archiveFile }
    val rules = layout.projectDirectory.file("ownership.txt")
    inputs.files(jar, rules)
    systemProperty("ownership.jar", jar.get().asFile.path)
    systemProperty("ownership.rules", rules.asFile.path)
}
