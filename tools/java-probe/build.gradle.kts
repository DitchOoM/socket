import org.gradle.internal.os.OperatingSystem

plugins {
    // No version: the Kotlin Gradle plugin jar is already on the build classpath (root applies the multiplatform plugin).
    id("org.jetbrains.kotlin.jvm")
    alias(libs.plugins.ktlint)
    id("com.ditchoom.conventions")
}

layer(com.ditchoom.conventions.LayerGroup.Support)

// :java-probe: what Java sees of today's API, as a plain Java 17 program, and the same program as a named module on the module path.
// Never published, no module depends on it. Written down in socket-design-drafts/java-slice-and-modules-2026-12-21.md.
//
//   ./gradlew :java-probe:stageProbe       the jars (build/probe/jars), the module path (build/probe/mods), the classes (build/probe/classes)
//   ./gradlew :java-probe:runProbe         the same, then run.sh with JDK 25 (CI's Linux test job): it calls by name what no compiler checks
//   tools/java-probe/run.sh <jdk home>     runs it on the class path and on the module path with that JDK

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(25)
}

// Gradle's own Java compile is the class-path build. The module's module-info.java is src/modapp/module-info.java, compiled by run.sh
// with the sources against the module path (Gradle would read a module-info.java in src/main/java as this project's own module).
tasks.compileJava {
    options.release.set(17)
}

val host =
    run {
        val os = OperatingSystem.current()
        val arch = if (System.getProperty("os.arch") in setOf("aarch64", "arm64")) "arm64" else "x64"
        (if (os.isMacOsX) "macos" else "linux") + "-$arch"
    }

dependencies {
    implementation(project(":"))
    implementation(project(":tcp"))
    implementation(project(":http"))
    implementation(project(":http-core"))
    implementation(project(":quic"))
    implementation(project(":quic-quiche"))
    implementation(libs.buffer)
    implementation(libs.kotlinx.coroutines.core)
}

// The host's libraries, so a run really connects. Their jars are staged by name: a host project is not a variant a consumer resolves.
val hostNatives = listOf(":tcp-natives:$host", ":udp-natives:$host", ":quic-quiche-natives:$host")

val stageProbe =
    tasks.register("stageProbe") {
        group = "verification"
        description = "Copies the run-time jars to build/probe/jars and the program's classes to build/probe/classes"
        val jars = configurations.runtimeClasspath
        val classes = tasks.compileJava.map { it.destinationDirectory }
        val out = layout.buildDirectory.dir("probe")
        dependsOn(tasks.compileJava)
        dependsOn(hostNatives.map { "$it:jar" })
        doLast {
            val target = out.get().asFile
            target.deleteRecursively()
            copy {
                from(jars.get().filter { it.name.endsWith(".jar") })
                into(target.resolve("jars"))
            }
            hostNatives.forEach { path ->
                copy {
                    from(project(path).tasks.named("jar"))
                    into(target.resolve("jars"))
                }
            }
            copy {
                from(classes)
                into(target.resolve("classes"))
            }
        }
    }

// Some of what the program calls it finds by reflection: only a run shows that a name is gone.
tasks.register<Exec>("runProbe") {
    group = "verification"
    description = "Runs the program on the class path and on the module path with JDK 25; red when a check of it fails"
    dependsOn(stageProbe)
    val launcher = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) }
    val script = file("run.sh")
    commandLine("sh", script.path)
    argumentProviders.add {
        listOf(
            launcher
                .get()
                .metadata.installationPath.asFile.path,
        )
    }
}
