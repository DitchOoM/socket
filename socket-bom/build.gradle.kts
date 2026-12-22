plugins {
    `java-platform`
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    signing
}

repositories {
    mavenCentral()
}

// :socket-bom (com.ditchoom:socket-bom): one version for every published socket-repo artifact. A consumer imports it
// with `implementation(platform("com.ditchoom:socket-bom:<version>"))` and names the artifacts it uses without versions.
// It lists exactly the modules that apply the publishing plugin, the BOM itself aside, so `:quic-quiche-sim`, the
// benchmarks and the tools, which never publish, are never in it. `checkSocketBom` compares that set with the checked-in
// `published-artifacts.txt`, so adding or retiring a published module is a reviewed change.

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

javaPlatform {
    allowDependencies()
}

// Read once every project is evaluated, because whether a module publishes is known only after its plugins applied.
val publishedArtifacts = sortedMapOf<String, String>()
gradle.projectsEvaluated {
    for (candidate in rootProject.allprojects) {
        if (candidate == project || !candidate.pluginManager.hasPlugin("com.vanniktech.maven.publish")) continue
        publishedArtifacts[candidate.property("artifactName").toString()] = candidate.path
    }
    publishedArtifacts.keys.forEach { dependencies.constraints.add("api", "$publishedGroupId:$it:${project.version}") }
}

val checkSocketBom =
    tasks.register("checkSocketBom") {
        group = "verification"
        description = "Fails if the BOM's artifacts differ from published-artifacts.txt, or list a module that never publishes"
        val listed = publishedArtifacts
        val expectedFile = layout.projectDirectory.file("published-artifacts.txt").asFile
        val neverPublished =
            setOf(
                ":quic-quiche-sim",
                ":hprof-suspended",
                ":docs-samples",
                ":ios-probe",
                ":js-slice",
                ":js-check-esm",
                ":js-check-cjs",
                ":benchmark-jvm",
                ":benchmark-android",
                ":benchmark-android-app",
                ":benchmark-baselineprofile",
            )
        doLast {
            val expected = expectedFile.readLines().filter { it.isNotBlank() }.toSet()
            val problems = mutableListOf<String>()
            (listed.keys - expected).forEach { problems += "published but not in ${expectedFile.name}: $it" }
            (expected - listed.keys).forEach { problems += "in ${expectedFile.name} but not published: $it" }
            listed.filterValues { it in neverPublished }.forEach { (artifact, path) ->
                problems +=
                    "$path must never publish, yet $artifact is listed"
            }
            if (problems.isNotEmpty()) throw GradleException(problems.joinToString("\n", "checkSocketBom:\n"))
        }
    }
tasks.named("check") { dependsOn(checkSocketBom) }

val isMainBranchGithub = System.getenv("GITHUB_REF") == "refs/heads/main"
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

ktlint {
    verbose.set(true)
    outputToConsole.set(true)
    android.set(true)
}
