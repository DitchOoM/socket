import com.ditchoom.conventions.LayerGroup

plugins {
    // No version: the Kotlin Gradle plugin jar is already on the build classpath (root applies the multiplatform
    // plugin, same jar), so the jvm plugin id is requested version-less.
    id("org.jetbrains.kotlin.jvm")
    alias(libs.plugins.ktlint)
    id("com.ditchoom.conventions")
}

layer(LayerGroup.ClientsAndAdapters)

// :api-prototype (package com.ditchoom.api.proto): a compile-only prototype of the consumer API capability model —
// the marker capabilities, the message delivery supertypes, the lanes and the sample APIs whose hand-written
// stand-ins take the place of what a KSP generator would emit. No networking, no I/O, no coroutine library, and
// NOT published: no maven-publish, no signing, nothing on another module's classpath. Its only job is that the
// wrong combinations of an API and an origin do not compile and the right ones do.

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
    // The prototype compiles on the JDK 25 toolchain, and its bytecode stays where the library's is: Java 17.
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}
tasks.withType<JavaCompile>().configureEach { options.release.set(17) }

dependencies {
    // The Kotlin standard library is the only main dependency; the plugin puts it on the classpath.
    testImplementation(kotlin("test"))
    testImplementation("dev.zacsweers.kctfork:core:${providers.gradleProperty("kctforkVersion").get()}")
}

// kctfork's KotlinCompilation is behind the compiler's ExperimentalCompilerApi; only the tests use it.
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestKotlin") {
    compilerOptions.freeCompilerArgs.add("-opt-in=org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi")
}

tasks.test {
    useJUnitPlatform()
}
