package com.ditchoom.udp.natives

/** A host `libditchoom_qnet` is built for: its file, as a classpath resource the matching `udp-natives-<host>` artifact brings. */
@InternalQnetApi
enum class QnetHost(
    val directory: String,
    private val extension: String,
) {
    LinuxX64("linux-x64", "so"),
    LinuxArm64("linux-arm64", "so"),
    MacosX64("macos-x64", "dylib"),
    MacosArm64("macos-arm64", "dylib"),
    ;

    /** The library's classpath resource. */
    val resource: String get() = "META-INF/native/$directory/lib${QnetLibrary.NAME}.$extension"

    companion object {
        /** The host this JVM runs on, or [QnetLoadRefusal.NoQnetForHost]. */
        fun ofThisJvm(): QnetHost = of(System.getProperty("os.name"), System.getProperty("os.arch"))

        /** The host a JVM names [osName] and [osArch]. */
        fun of(
            osName: String,
            osArch: String,
        ): QnetHost {
            val os = osName.lowercase()
            val x64 = osArch.lowercase() in setOf("amd64", "x86_64")
            val arm64 = osArch.lowercase() in setOf("aarch64", "arm64")
            return when {
                "linux" in os && x64 -> LinuxX64
                "linux" in os && arm64 -> LinuxArm64
                ("mac" in os || "darwin" in os) && x64 -> MacosX64
                ("mac" in os || "darwin" in os) && arm64 -> MacosArm64
                else -> throw QnetLoadRefusal.NoQnetForHost(osName, osArch)
            }
        }
    }
}
