// The minSdk regression guard: a minimal Android APPLICATION with minSdk 28 that depends on every
// library module an Android user consumes, as PUBLISHED. Assembling it runs the manifest merger over
// every AAR in the graph, our own and the transitive ones, so any dependency that declares a higher
// minSdk fails the build with "uses-sdk:minSdkVersion 28 cannot be smaller than version N declared in
// library ...".
//
// That is not hypothetical: a module that declared a lower minSdk than a dependency it pulled in
// (buffer-crypto's Android artifact declares 28) failed to build for every app between the two. Nothing in the library builds can see this: a library's own manifest merge does not check its
// dependencies' minSdk against its own, only an application's does.
//
// No emulator. The app's one source file calls each module an app uses (tcp, udp, quic, http, network-monitor), so what it checks is
// the dependency graph (manifest merge, AAR metadata, dexing at minSdk 28) and also that a consumer compiles, shrinks with R8 and
// lints at the lowest compileSdk the AARs allow (`minCompileSdkOfApps` in the root build.gradle.kts, the number every AAR
// carries as minCompileSdk).
//
// Parameterised like .ci/consumer-smoke: -PsocketVersion + -PmavenRepoPath point it at the merged
// maven-local repo in CI; without -PmavenRepoPath it reads mavenLocal().
// AGP's built-in Kotlin compiles this app's sources; it would otherwise be the one AGP ships (older than the libraries' metadata), so the
// build's own version, from the root catalog, is put on the build classpath first, as scripts/footprint/app does.
buildscript {
    val kotlinVersion =
        Regex("""(?m)^kotlin\s*=\s*"([^"]+)"""")
            .find(file("../../gradle/libs.versions.toml").readText())
            ?.groupValues
            ?.get(1)
            ?: error("kotlin not found in gradle/libs.versions.toml")
    repositories {
        google()
        mavenCentral()
    }
    dependencies { classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:$kotlinVersion") }
}

plugins {
    id("com.android.application")
}

// The compileSdk an app needs for our AARs: the one value the root build writes into every AAR. Read from there, so this app compiles
// with exactly it and can never drift from it.
val appCompileSdk =
    Regex("""(?m)^val minCompileSdkOfApps\s*=\s*(\d+)""")
        .find(file("../../build.gradle.kts").readText())
        ?.groupValues
        ?.get(1)
        ?.toInt()
        ?: error("minCompileSdkOfApps not found in the root build.gradle.kts")

val socketVersion = findProperty("socketVersion") as String? ?: error("pass -PsocketVersion=<version under test>")
val mavenRepoPath = findProperty("mavenRepoPath") as String?

// The floor this check holds the published modules to. Raising it hides exactly the regression this
// build exists to catch; it moves only when the libraries' own minSdk moves.
val consumerMinSdk = 28

repositories {
    if (mavenRepoPath != null) {
        maven(url = uri(file(mavenRepoPath)))
    } else {
        mavenLocal()
    }
    google()
    mavenCentral()
}

android {
    namespace = "com.ditchoom.minsdkconsumer"
    // Exactly the number the AARs ask for (not the library modules' own compileSdk): checkAarMetadata accepts their AARs, and the
    // compilation proves nothing of ours needs an API above it.
    compileSdk = appCompileSdk
    defaultConfig {
        applicationId = "com.ditchoom.minsdkconsumer"
        minSdk = consumerMinSdk
        targetSdk = appCompileSdk
        versionCode = 1
        versionName = "1"
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    lint {
        abortOnError = true
        checkReleaseBuilds = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// The same modules as a JVM program gets them, for checkClassesLink only.
val jvmProgram by configurations.creating {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.STANDARD_JVM))
        attribute(Attribute.of("org.jetbrains.kotlin.platform.type", String::class.java), "jvm")
    }
}

dependencies {
    for (module in listOf(
        "tcp",
        "http",
        "quic-quiche",
        "quic",
        "http3",
        "webtransport",
        "websocket",
        "udp",
        "network-monitor",
        "transport-network",
        "transport",
    )) {
        implementation("com.ditchoom:$module:$socketVersion")
        jvmProgram("com.ditchoom:$module:$socketVersion")
    }
}

// Every class of the published modules and of what they depend on links, on Android and on the JVM: the modules are compiled one by one,
// and a class that overrides what another module made final is refused by the runtime at its first use (scripts/ClassLinkCheck.java).
val linkCheck = file("../../scripts/ClassLinkCheck.java").path
val checkAndroidClassesLink by tasks.registering(Exec::class) {
    val classes =
        configurations.named("releaseRuntimeClasspath").map {
            it.incoming.artifactView { attributes.attribute(Attribute.of("artifactType", String::class.java), "android-classes-jar") }.files
        }
    inputs.files(classes)
    val androidJar = androidComponents.sdkComponents.bootClasspath.map { it.first().asFile.path }
    commandLine("java", linkCheck, "--android")
    argumentProviders.add { listOf(androidJar.get()) + classes.get().map { it.path } }
}
val checkJvmClassesLink by tasks.registering(Exec::class) {
    inputs.files(jvmProgram)
    commandLine("java", linkCheck)
    argumentProviders.add { jvmProgram.map { it.path } }
}
tasks.register("checkClassesLink") { dependsOn(checkAndroidClassesLink, checkJvmClassesLink) }
