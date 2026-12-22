import com.ditchoom.conventions.LayerExtension
import com.ditchoom.conventions.LayerGroup
import com.vanniktech.maven.publish.JavaLibrary
import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.MavenPublishBaseExtension
import com.vanniktech.maven.publish.SourcesJar

plugins {
    alias(libs.plugins.maven.publish) apply false
    alias(libs.plugins.ktlint)
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Engines)

// The quiche libraries com.ditchoom:quic loads on a JVM, one artifact per host, so an app ships the hosts it runs
// on. Each jar holds META-INF/native/<host>/, where HostNatives (quic) looks; `quic-quiche-natives-all` depends on
// every one. Nothing here compiles: the libraries are the ones :quic-quiche, or CI's native jobs, put in
// quic-quiche/libs/quiche/<host>/lib. libditchoom_qnet is :udp-natives' (udp-natives-<host>, which each host artifact
// brings). A host's artifact publishes only from a machine that has its libraries: in CI the
// macOS ones from the Apple publish job, the rest from the Linux one; validate-artifacts.yaml fails a release that lacks
// one (.github/scripts/verify-quiche-jvm-natives.sh).

repositories { mavenCentral() }

evaluationDependsOn(":quic-quiche")

val quic = project(":quic-quiche")
val hosts = listOf("linux-x64", "linux-arm64", "macos-x64", "macos-arm64", "windows-x64")
val thisHost =
    (if (System.getProperty("os.name").startsWith("Mac")) "macos" else "linux") +
        (if (System.getProperty("os.arch") == "aarch64") "-arm64" else "-x64")

subprojects {
    apply(plugin = "java-library")
    apply(plugin = "com.vanniktech.maven.publish")
    apply(plugin = "signing")
    apply(plugin = "com.ditchoom.conventions")

    repositories { mavenCentral() }

    group = property("publishedGroupId").toString()
    version = rootProject.version

    val artifact = property("artifactName").toString()
    extensions.configure<BasePluginExtension> { archivesName.set(artifact) }
    extensions.configure<JavaPluginExtension> {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    val isMainBranchGithub = System.getenv("GITHUB_REF") == "refs/heads/main"
    val signingInMemoryKey = findProperty("signingInMemoryKey")
    val signingInMemoryKeyPassword = findProperty("signingInMemoryKeyPassword")
    val shouldSignAndPublish = isMainBranchGithub && signingInMemoryKey is String && signingInMemoryKeyPassword is String
    if (shouldSignAndPublish) {
        extensions.configure<SigningExtension> {
            useInMemoryPgpKeys(signingInMemoryKey as String, signingInMemoryKeyPassword as String)
        }
    }
    extensions.configure<MavenPublishBaseExtension> {
        // Maven Central requires a sources and a javadoc jar of every artifact; there is nothing to put in them.
        configure(JavaLibrary(javadocJar = JavadocJar.Empty(), sourcesJar = SourcesJar.Sources()))
        if (shouldSignAndPublish) {
            publishToMavenCentral()
            signAllPublications()
        }
        coordinates(group.toString(), artifact, version.toString())
        pom {
            name.set(property("libraryName").toString())
            description.set(property("libraryDescription").toString())
            url.set(property("siteUrl").toString())
            licenses {
                license {
                    name.set(property("licenseName").toString())
                    url.set(property("licenseUrl").toString())
                }
            }
            developers {
                developer {
                    id.set(property("developerId").toString())
                    name.set(property("developerName").toString())
                    email.set(property("developerEmail").toString())
                }
            }
            organization { name.set(property("developerOrg").toString()) }
            scm {
                connection.set(property("gitUrl").toString())
                developerConnection.set(property("gitUrl").toString())
                url.set(property("siteUrl").toString())
            }
        }
    }
}

for (host in hosts) {
    project(":quic-quiche-natives:$host") {
        extensions.getByType<LayerExtension>()(LayerGroup.Engines) {
            // The datagram engine's library of the host, which QUIC runs on (runtimeOnly): its own artifact, beside quiche's.
            if (host != "windows-x64") mayUse(":udp-natives:$host")
        }
        // The datagram engine's library of the host, which QUIC runs on: its own artifact, beside quiche's. Windows has none.
        if (host != "windows-x64") dependencies.add("runtimeOnly", project(":udp-natives:$host"))
        val libDir = quic.projectDir.resolve("libs/quiche/$host/lib")
        val libraries = property("natives").toString().split(',').map(libDir::resolve)
        tasks.named<Jar>("jar") {
            into("META-INF/native/$host") { from(libraries) }
            // The licences of the code inside libquiche (quiche, BoringSSL, the Rust crates), which the binary must carry.
            into("META-INF/third-party/quic-quiche-natives-$host") {
                from(rootProject.file("THIRD_PARTY_NOTICES")) { include("quiche.md", "boringssl.md", "quiche-rust-crates.md") }
            }
            // This machine's own libraries are built on demand; any other host's are packaged if they are there.
            if (host == thisHost) dependsOn(quic.tasks.named("prepareQuicheNativeLib"))
            mustRunAfter(
                quic.tasks.matching {
                    it.name.startsWith("buildQuiche") || it.name.startsWith("buildJvmJniShim")
                },
            )
        }
        tasks.withType<AbstractPublishToMaven>().configureEach {
            onlyIf("this machine has the libraries of $host") { libraries.all { it.isFile } }
        }
    }
}

project(":quic-quiche-natives:all") {
    extensions.getByType<LayerExtension>()(LayerGroup.Engines) {
        for (host in hosts) {
            // :all brings every host artifact (runtimeOnly), so an application ships all of them with one dependency.
            mayUse(":quic-quiche-natives:$host")
        }
    }
    dependencies {
        for (host in hosts) add("runtimeOnly", project(":quic-quiche-natives:$host"))
    }
}

ktlint {
    verbose.set(true)
    outputToConsole.set(true)
    android.set(true)
}
