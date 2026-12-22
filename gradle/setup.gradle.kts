@file:Suppress("unused")

import groovy.util.Node
import groovy.xml.XmlParser
import java.net.URI

class Version(
    val major: UInt,
    val minor: UInt,
    val patch: UInt,
    val snapshot: Boolean,
) {
    fun incrementMajor() = Version(major + 1u, 0u, 0u, snapshot)

    fun incrementMinor() = Version(major, minor + 1u, 0u, snapshot)

    fun incrementPatch() = Version(major, minor, patch + 1u, snapshot)

    fun snapshot() = Version(major, minor, patch, true)

    fun isVersionZero() = major == 0u && minor == 0u && patch == 0u

    override fun toString(): String =
        if (snapshot) {
            "$major.$minor.$patch-SNAPSHOT"
        } else {
            "$major.$minor.$patch"
        }
}

/** Maven Central listed no `MAJOR.MINOR.PATCH` release; [listed] is every version it did list. */
class NoReleaseVersionException(
    val listed: List<String>,
) : IllegalStateException("No release version (MAJOR.MINOR.PATCH, no suffix) among the ${listed.size} versions listed: $listed")

private val releaseVersion = Regex("""(\d+)\.(\d+)\.(\d+)""")

/** The highest `MAJOR.MINOR.PATCH` in [listed]; a prerelease (`5.0.0-alpha01`) or any other entry is not a release and is skipped. */
fun highestRelease(listed: List<String>): Version =
    listed
        .mapNotNull { entry ->
            releaseVersion.matchEntire(entry.trim())?.destructured?.let { (major, minor, patch) ->
                val parts = listOf(major, minor, patch).map { it.toUIntOrNull() }
                if (parts.any { it == null }) null else Version(parts[0]!!, parts[1]!!, parts[2]!!, false)
            }
        }.maxWithOrNull(compareBy({ it.major }, { it.minor }, { it.patch }))
        ?: throw NoReleaseVersionException(listed)

private var latestVersion: Version = Version(0u, 0u, 0u, true)

fun getLatestVersion(): Version {
    val cached = latestVersion
    if (!cached.isVersionZero()) {
        return cached
    }
    val xml = URI("https://repo1.maven.org/maven2/com/ditchoom/${rootProject.name}/maven-metadata.xml").toURL().readText()
    val listed =
        XmlParser()
            .parseText(xml)
            .depthFirst()
            .filterIsInstance<Node>()
            .filter { it.name() == "version" }
            .map { it.text() }
    val result = highestRelease(listed)
    latestVersion = result
    return result
}

fun getNextVersion(snapshot: Boolean): Version {
    var v = getLatestVersion()
    if (snapshot) {
        v = v.snapshot()
    }
    if (project.hasProperty("incrementMajor") && project.property("incrementMajor") == "true") {
        return v.incrementMajor()
    } else if (project.hasProperty("incrementMinor") && project.property("incrementMinor") == "true") {
        return v.incrementMinor()
    }
    return v.incrementPatch()
}

project.extra.set("getNextVersion", ::getNextVersion)
project.extra.set("highestRelease", ::highestRelease)
