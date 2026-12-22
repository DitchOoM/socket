import com.ditchoom.conventions.LayerGroup

plugins {
    // No version: the Kotlin Gradle plugin jar is already on the build classpath (root applies the multiplatform
    // plugin, same jar), so the jvm plugin id is requested version-less.
    id("org.jetbrains.kotlin.jvm")
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    signing
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Support) {
    // the shared half of the generated clients: codec lookup, the text rule of a part, the processor driver
    mayUse(":api-ksp")
}

// :http-ksp (com.ditchoom:http-ksp, package com.ditchoom.http.ksp): the KSP2 processor that turns an annotated
// `interface XApi` into the client `fun XApi(http, …): XApi` running on :http. Build-time only: no artifact of the app's
// runtime classpath depends on it. It reads the annotations of com.ditchoom.http.api by qualified name; that library is
// not a dependency either.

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

// :api-ksp resolves buffer-codec-processor from ~/.m2 while buffer has not shipped the public lookup; see its build file.
providers.gradleProperty("bufferCodecProcessorVersion").orNull?.let { local ->
    repositories {
        mavenLocal { content { includeVersion("com.ditchoom", "buffer-codec-processor", local) } }
    }
}

kotlin {
    jvmToolchain(25)
    // A processor runs inside the consumer's build JVM, which may be as old as Java 17: Java 17 bytecode.
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    explicitApi()
}
tasks.withType<JavaCompile>().configureEach { options.release.set(17) }

dependencies {
    implementation("com.google.devtools.ksp:symbol-processing-api:${libs.versions.ksp.get()}")
    implementation("com.squareup:kotlinpoet:${providers.gradleProperty("kotlinpoetVersion").get()}")
    implementation("com.squareup:kotlinpoet-ksp:${providers.gradleProperty("kotlinpoetVersion").get()}")
    // The shared half: call shapes, codec lookup, path-part text rule, receive loops, the processor driver.
    implementation(project(":api-ksp"))
    testImplementation(kotlin("test"))
    testImplementation("dev.zacsweers.kctfork:ksp:${providers.gradleProperty("kctforkVersion").get()}")
    // What generated code compiles against in the processor tests (their classpath is inherited).
    testImplementation(project(":http"))
    testImplementation(project(":http-json"))
}

// kctfork's KotlinCompilation is behind the compiler's ExperimentalCompilerApi; only the tests use it.
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestKotlin") {
    compilerOptions.freeCompilerArgs.add("-opt-in=org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi")
}

tasks.test {
    useJUnitPlatform()
    // Golden files: -PupdateGolden=true rewrites them from the processor's output instead of comparing.
    systemProperty("updateGolden", providers.gradleProperty("updateGolden").getOrElse("false"))
    systemProperty(
        "goldenDir",
        layout.projectDirectory
            .dir("src/test/golden")
            .asFile.absolutePath,
    )
}

// --- Publishing --- (coordinates from http-ksp/gradle.properties; signing as for the sibling modules)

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
