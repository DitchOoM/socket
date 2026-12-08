import com.vanniktech.maven.publish.JavaLibrary
import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.MavenPublishBaseExtension
import com.vanniktech.maven.publish.SourcesJar

plugins {
    alias(libs.plugins.maven.publish) apply false
    alias(libs.plugins.ktlint)
}

// The quiche libraries com.ditchoom:socket-quic loads on a JVM, one artifact per host, so an app ships the hosts it runs
// on. Each jar holds META-INF/native/<host>/, where HostNatives (socket-quic) looks; `socket-quic-natives-all` depends on
// every one. Nothing here compiles: the libraries are the ones :socket-quic, or CI's native jobs, put in
// socket-quic/libs/quiche/<host>/lib. A host's artifact publishes only from a machine that has its libraries: in CI the
// macOS ones from the Apple publish job, the rest from the Linux one; validate-artifacts.yaml fails a release that lacks
// one (.github/scripts/verify-quiche-jvm-natives.sh).

repositories { mavenCentral() }

evaluationDependsOn(":socket-quic")

val quic = project(":socket-quic")
val hosts = listOf("linux-x64", "linux-arm64", "macos-x64", "macos-arm64", "windows-x64")
val thisHost =
    (if (System.getProperty("os.name").startsWith("Mac")) "macos" else "linux") +
        (if (System.getProperty("os.arch") == "aarch64") "-arm64" else "-x64")

subprojects {
    apply(plugin = "java-library")
    apply(plugin = "com.vanniktech.maven.publish")
    apply(plugin = "signing")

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
    project(":socket-quic-natives:$host") {
        val libDir = quic.projectDir.resolve("libs/quiche/$host/lib")
        val libraries = property("natives").toString().split(',').map(libDir::resolve)
        tasks.named<Jar>("jar") {
            into("META-INF/native/$host") { from(libraries) }
            // This machine's own libraries are built on demand; any other host's are packaged if they are there.
            if (host == thisHost) dependsOn(quic.tasks.named("prepareQuicheNativeLib"))
            mustRunAfter(quic.tasks.matching { it.name.startsWith("buildQuiche") || it.name.startsWith("buildJvmJniShim") })
        }
        tasks.withType<AbstractPublishToMaven>().configureEach {
            onlyIf("this machine has the libraries of $host") { libraries.all { it.isFile } }
        }
    }
}

project(":socket-quic-natives:all") {
    dependencies {
        for (host in hosts) add("runtimeOnly", project(":socket-quic-natives:$host"))
    }
}

ktlint {
    verbose.set(true)
    outputToConsole.set(true)
    android.set(true)
}
