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

layer(LayerGroup.Support)

// :api-ksp (com.ditchoom:api-ksp, package com.ditchoom.api.ksp): what every generated client shares, and nothing of any one
// protocol: the call shapes, the lookup of a message's codec (parameter, then interface, then type), the text rule for a value
// that becomes a path part or a topic level and back, value classes as parameters, the one receive loop of each pair of route values and message,
// errors at the source line, and the driver that runs a front end (:http-ksp now, the MQTT generator next). It names neither
// HTTP nor MQTT. Build-time only: no artifact of an app's runtime classpath depends on it.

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

// The public lookup this module calls was added to buffer's processor after alpha08 (branch a11/api-ksp-support of buffer). Until buffer
// ships it, -PbufferCodecProcessorVersion=<version> takes a snapshot published with publishToMavenLocal; it is resolved from ~/.m2 for
// that one artifact and never put in the version catalog.
// The buffer-codec annotations and schema: the catalog's buffer, or -PbufferCodecVersion while the catalog still pins an older alpha.
val bufferCodecVersion = providers.gradleProperty("bufferCodecVersion").orElse(libs.versions.buffer)
val bufferProcessorVersion = providers.gradleProperty("bufferCodecProcessorVersion").orElse(libs.versions.buffer)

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
    // buffer-codec's own lookup of @UseCodec (parameter, then interface, then type), so that the generated clients
    // find a codec exactly as buffer-codec does. Only the processor's classes are needed, not its buffer-codec dependencies.
    implementation("com.ditchoom:buffer-codec-processor:${bufferProcessorVersion.get()}") { isTransitive = false }
    // What that processor's own classes load (its model of a codec); at the catalog's buffer version.
    implementation("com.ditchoom:buffer-codec-schema:${bufferCodecVersion.get()}")
    testImplementation(kotlin("test"))
    testImplementation("dev.zacsweers.kctfork:ksp:${providers.gradleProperty("kctforkVersion").get()}")
    // The annotations the tests' sources use (@ProtocolMessage, @UseCodec, @Packed) and the codec interfaces.
    testImplementation("com.ditchoom:buffer-codec:${bufferCodecVersion.get()}")
}

// kctfork's KotlinCompilation is behind the compiler's ExperimentalCompilerApi; only the tests use it.
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestKotlin") {
    compilerOptions.freeCompilerArgs.add("-opt-in=org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi")
}

tasks.test {
    useJUnitPlatform()
}

// The allocation test again with only the first JIT tier (C1, no escape analysis): a value class that is not boxed is the compiler's
// doing, not the optimizer's, and this proves it.
tasks.register<Test>("testC1") {
    description = "Runs the receive-loop allocation test on C1 only"
    group = "verification"
    useJUnitPlatform()
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter.includeTestsMatching("*ReceiveLoopsAllocationTest")
    jvmArgs("-XX:TieredStopAtLevel=1")
}
tasks.matching { it.name == "check" }.configureEach { dependsOn("testC1") }

// --- Publishing --- (coordinates from api-ksp/gradle.properties; signing as for the sibling modules)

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
