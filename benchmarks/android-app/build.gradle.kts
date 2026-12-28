import com.ditchoom.conventions.LayerGroup
import java.security.MessageDigest
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

// A minimal app that exercises the library the way an application's first requests would — a TCP
// loopback round trip, then a QUIC handshake, stream round trips and stream-per-request — so that
// :benchmark-baselineprofile can record which library methods run, and measure first-request time with
// and without the resulting baseline profile. Never published.
//
// Generate the libraries' baseline profiles (Gradle-managed emulator, no device needed; CI runs scripts/baseline-profile.sh, which does this):
//
//   ./gradlew :benchmark-android-app:generateReleaseBaselineProfile :benchmark-android-app:distributeBaselineProfile \
//       -PappleTargets=false
//
// generateReleaseBaselineProfile writes the app-wide profile to src/release/generated/baselineProfiles/ (every class the app ran);
// distributeBaselineProfile keeps the rules for the classes of the modules of baseline-profile-modules.txt, splits them by the module each
// class is compiled into and writes build/baseline-profile/bundle/<artifactId>/baseline-prof.txt. The profile is a build product: CI puts the
// bundle into the AARs it stages; a local build packages it with -PbaselineProfileBundle=<that directory>.
plugins {
    // No version: AGP is already on the build classpath through the root project's com.android.library.
    id("com.android.application")
    kotlin("android")
    id("androidx.baselineprofile")
    alias(libs.plugins.ktlint)
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Support)

repositories {
    google()
    mavenCentral()
}

// Copies the committed test certificate pair (quic-quiche/testcerts, valid to 2047) into a
// generated resource dir as certs/cert.crt and certs/cert.key, which the code reads as Java resources.
// Not :quic-quiche's androidInstrumentedTest resources: that dir also receives certs its own
// tasks generate, which this module must neither depend on nor race.
abstract class CopyBenchmarkCerts : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val certs: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val dir = outputDir.get().asFile.resolve("certs")
        dir.deleteRecursively()
        dir.mkdirs()
        certs.forEach { it.copyTo(dir.resolve(it.name)) }
    }
}

val testCerts = rootProject.files("quic-quiche/testcerts/cert.crt", "quic-quiche/testcerts/cert.key")

// Out of the repo-wide `connectedAndroidTest` / `connectedCheck`: android_integration.yaml's emulator
// lane runs those aggregates across every project, and benchmarks are not instrumented tests. They run
// only when asked for by name (the android-benchmark job, baseline-profile.yaml). AGP attaches each
// variant's connected task to the aggregates while it creates variants, after this script runs, so
// the detach waits for every project to finish evaluating.
gradle.projectsEvaluated {
    tasks
        .matching { it.name in setOf("connectedAndroidTest", "connectedCheck", "deviceAndroidTest", "deviceCheck") }
        .configureEach { setDependsOn(emptyList<Any>()) }
}

android {
    namespace = "com.ditchoom.benchmark.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.ditchoom.benchmark.app"
        // The library floor: every published module and com.ditchoom:buffer-crypto-android declare 28.
        minSdk = 28
        targetSdk = 37
        versionCode = 1
        versionName = "1"
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Signed with the debug key so the benchmark can install it; it is never distributed.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

androidComponents {
    onVariants { variant ->
        val copy =
            tasks.register<CopyBenchmarkCerts>("copyBenchmarkCerts${variant.name.replaceFirstChar { it.uppercase() }}") {
                certs.from(testCerts)
            }
        variant.sources.resources?.addGeneratedSourceDirectory(copy, CopyBenchmarkCerts::outputDir)
    }
}

kotlin {
    jvmToolchain(25)
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

baselineProfile {
    // Generated on demand, never as a side effect of assembling the app.
    automaticGenerationDuringBuild = false
    saveInSrc = true
    // No filter here: distributeBaselineProfile keeps exactly the rules whose class one of this
    // library's AARs compiles, so kotlinx, buffer and the app's own classes are dropped there.
}

dependencies {
    implementation(project(":"))
    implementation(project(":tcp"))
    implementation(project(":file"))
    implementation(project(":quic-quiche"))
    // The web requests of the workload: the client (HTTP/1.1, HTTP/2), its HTTP/3 connector and the HTTP/3 server.
    implementation(project(":http"))
    implementation(project(":http-quic"))
    implementation(project(":http3"))
    implementation(libs.buffer)
    implementation(libs.kotlinx.coroutines.core)
    // Installs a shipped baseline profile at first launch on devices that do not get it from the store,
    // which is what lets the startup benchmark measure the profile at all.
    implementation("androidx.profileinstaller:profileinstaller:${providers.gradleProperty("androidxProfileInstallerVersion").get()}")
    baselineProfile(project(":benchmark-baselineprofile"))
}

ktlint {
    filter {
        exclude { it.file.path.contains("/build/") }
    }
}

// ── Splitting the app-wide profile into the libraries ───────────────────────────────────────────────
//
// A rule belongs to the library whose AAR holds its class. Classes are matched against each library's compiled release classes, so a
// package two modules share still splits correctly. The modules are the lines of baseline-profile-modules.txt (the one place that names
// them): each is written to build/baseline-profile/bundle/<artifactId>/baseline-prof.txt, and a module of the list that ends with no
// rule fails the task (the workload runs nothing of it, or the profile is wrong).
val profileModules =
    file("baseline-profile-modules.txt")
        .readLines()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .associate { line -> line.trim().split(Regex("\\s+")).let { it[0] to it[1] } }
val profileBundle = layout.buildDirectory.dir("baseline-profile/bundle")

tasks.register("distributeBaselineProfile") {
    group = "baseline profile"
    description =
        "Splits src/release/generated/baselineProfiles/baseline-prof.txt into " +
        "build/baseline-profile/bundle/<artifactId>/baseline-prof.txt, one per module of baseline-profile-modules.txt."
    notCompatibleWithConfigurationCache("reads other projects' outputs; run by hand")
    val generated = layout.projectDirectory.file("src/release/generated/baselineProfiles/baseline-prof.txt")
    val aars = profileModules.keys.associateWith { path -> project(path).layout.buildDirectory.dir("outputs/aar") }
    dependsOn(profileModules.keys.map { "$it:bundleReleaseAar" })
    mustRunAfter("generateReleaseBaselineProfile")
    doLast {
        val profile = generated.asFile
        check(profile.isFile) { "No generated profile at $profile; run :benchmark-android-app:generateReleaseBaselineProfile first." }
        val classesByModule =
            aars.mapValues<String, Provider<Directory>, Set<String>> { (path, dir) ->
                val aar =
                    dir
                        .get()
                        .asFile
                        .listFiles { f -> f.name.endsWith("-release.aar") }
                        ?.singleOrNull()
                        ?: error("expected exactly one release AAR in ${dir.get()} for $path")
                ZipFile(aar).use { zip ->
                    val classesJar = zip.getEntry("classes.jar")
                    val names = mutableSetOf<String>()
                    ZipInputStream(zip.getInputStream(classesJar)).use { jar ->
                        generateSequence { jar.nextEntry }.forEach { e ->
                            if (e.name.endsWith(".class")) names += e.name.removeSuffix(".class")
                        }
                    }
                    names
                }
            }

        // A profile line is [flags]Lpkg/Class;[->method...]; the class is everything up to the first ';'.
        fun classOf(line: String): String = line.trimStart('H', 'S', 'P').removePrefix("L").substringBefore(';')
        val byModule = profileModules.keys.associateWith { mutableListOf<String>() }
        val unplaced = mutableListOf<String>()
        profile.readLines().filter { it.isNotBlank() && !it.startsWith("#") }.forEach { line ->
            // A rule belongs to the AAR whose classes.jar holds its class; the others (buffer's, kotlinx', androidx', the app's) are dropped:
            // a profile names only classes of its own AAR (BaselineProfileClassesCheck holds every release to it).
            val owner = profileModules.keys.firstOrNull { classOf(line) in classesByModule.getValue(it) }
            if (owner != null) byModule.getValue(owner) += line else unplaced += line
        }
        val out = profileBundle.get().asFile
        out.deleteRecursively()
        val empty = byModule.filterValues { it.isEmpty() }.keys
        check(empty.isEmpty()) {
            "no rule for ${empty.joinToString()}: the workload runs nothing of it, so its AAR would ship no profile. " +
                "Add what it runs to the app's workload, or take the module off benchmarks/android-app/baseline-profile-modules.txt."
        }
        val manifest = StringBuilder()
        for ((path, lines) in byModule) {
            val artifact = profileModules.getValue(path)
            val file = out.resolve("$artifact/baseline-prof.txt")
            file.parentFile.mkdirs()
            file.writeText(
                "# Baseline profile for $artifact, generated by :benchmark-android-app:generateReleaseBaselineProfile and split by\n" +
                    "# :benchmark-android-app:distributeBaselineProfile. A build product: never edit or commit.\n" +
                    lines.sorted().joinToString("\n") + "\n",
            )
            val sha = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
            manifest.append("$artifact\t${lines.size}\t$sha\n")
            logger.lifecycle("$path: ${lines.size} rules -> ${file.relativeTo(rootDir)}")
        }
        out.resolve("manifest.tsv").writeText("# artifactId\trules\tsha256\n$manifest")
        if (unplaced.isNotEmpty()) {
            logger.lifecycle("${unplaced.size} rules are for classes outside these modules (kotlinx, buffer, androidx, the app), dropped")
        }
    }
}
