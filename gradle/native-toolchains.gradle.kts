// The one Android NDK that builds published Android natives (libquiche, libquiche_jni, libditchoom_qnet): `androidNdk` in
// native-toolchains.properties. Applied by :quic-quiche and :udp-natives; sets these extra properties on the applying project:
//
//   xcodePin           the Xcode version CI selects for Apple builds
//   androidNdkPin      the pinned version, e.g. 27.3.13750724
//   androidNdkDir      the NDK directory whose source.properties says exactly that version, or null
//   androidNdkProblem  null when there is nothing to complain about: either the pinned NDK was found, or this machine has no Android
//                      SDK at all (a JVM-only build then simply has no Android native tasks). Otherwise why the pinned NDK is missing, with
//                      the install command; the Android native tasks register anyway and throw this when they would have to build.
//
// An NDK of another version is never used: published binaries must not depend on what the machine or the runner image carries.

import java.util.Properties

val toolchains = Properties().apply { rootProject.file("native-toolchains.properties").reader().use { load(it) } }
val pin: String =
    toolchains.getProperty("androidNdk")
        ?: throw GradleException("native-toolchains.properties has no androidNdk=<version>")
// The Xcode of CI's Apple builds. Locally only a warning (see quic-quiche's warnIfXcodeDiffers): a Mac may carry another one.
extra["xcodePin"] =
    toolchains.getProperty("xcode")
        ?: throw GradleException("native-toolchains.properties has no xcode=<version>")

fun revisionOf(dir: File): String? =
    dir
        .resolve("source.properties")
        .takeIf { it.isFile }
        ?.readLines()
        ?.firstOrNull { it.trim().startsWith("Pkg.Revision") }
        ?.substringAfter("=")
        ?.trim()

val sdkRoot: File? =
    (System.getenv("ANDROID_SDK_ROOT") ?: System.getenv("ANDROID_HOME"))?.let(::File)?.takeIf { it.isDirectory }
val candidates: List<File> =
    listOfNotNull(
        System.getenv("ANDROID_NDK_HOME")?.let(::File),
        sdkRoot?.resolve("ndk/$pin"),
        File(System.getProperty("user.home"), "Android/ndk/$pin"),
    ).filter { it.isDirectory }
val found: File? = candidates.firstOrNull { revisionOf(it) == pin }
val installed: List<String> =
    listOfNotNull(
        System.getenv("ANDROID_NDK_HOME")?.let(::File),
        *(sdkRoot?.resolve("ndk")?.listFiles() ?: emptyArray()),
        *(File(System.getProperty("user.home"), "Android/ndk").listFiles() ?: emptyArray()),
    ).filter { it.isDirectory }.map { "${it.name} (${revisionOf(it) ?: "no source.properties"})" }

extra["androidNdkPin"] = pin
extra["androidNdkDir"] = found
extra["androidNdkProblem"] =
    when {
        found != null -> null
        sdkRoot == null && installed.isEmpty() -> null
        else ->
            "Android NDK $pin is not installed${if (installed.isEmpty()) "" else " (found: ${installed.joinToString()})"}. " +
                "Published Android natives are built with exactly that NDK, so no other one is used. Install it with: " +
                "sdkmanager --install \"ndk;$pin\" (ANDROID_HOME=${sdkRoot ?: "<your Android SDK>"}); " +
                "it is named in native-toolchains.properties."
    }
