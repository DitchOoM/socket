package com.ditchoom.quic.quiche.sim

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Why this JVM has no simulation library to pin. */
sealed interface SimLibraryAbsence {
    /** No simulation natives are built for this host. */
    class UnsupportedHost(
        val os: String,
        val arch: String,
    ) : SimLibraryAbsence

    /**
     * [resource] is not on the classpath: this JVM runs the production library. A test that seeds quiche runs in
     * a simulation test task, which puts the simulation image first.
     */
    class NotOnClasspath(
        val resource: String,
    ) : SimLibraryAbsence

    /**
     * The pin library did not link: the engine's binding has not loaded `libquiche_sim`, which the pin library
     * resolves by name, or it loaded the production library.
     */
    class NotLinked(
        val cause: UnsatisfiedLinkError,
    ) : SimLibraryAbsence
}

/** A test asked for the simulation library's entropy pin in a JVM that has none, for [absence]. */
class SimLibraryAbsentException(
    val absence: SimLibraryAbsence,
) : IllegalStateException(
        when (absence) {
            is SimLibraryAbsence.UnsupportedHost -> "no simulation quiche library for ${absence.os} ${absence.arch}"
            is SimLibraryAbsence.NotOnClasspath ->
                "${absence.resource} is not on the classpath: this JVM runs the production quiche library, and a " +
                    "test that seeds quiche belongs to a simulation test task"
            is SimLibraryAbsence.NotLinked -> "the simulation pin library did not link: ${absence.cause.message}"
        },
        when (absence) {
            is SimLibraryAbsence.NotLinked -> absence.cause
            is SimLibraryAbsence.UnsupportedHost, is SimLibraryAbsence.NotOnClasspath -> null
        },
    )

/**
 * The entropy pin of the simulation library (`libquiche_sim`) this JVM runs its engine on.
 *
 * The pin is a library of its own, `libquiche_sim_pin`, that links the engine by name. It is loaded when this
 * object is first used, which must be after the engine's binding loaded `libquiche_sim`: the pin library then
 * resolves to that image, and the thread-local state it sets is the one the engine's draws read.
 */
object QuicheSimLibrary {
    private val bound: Bound = bind()

    /** The pin, or [SimLibraryAbsentException] in a JVM that runs the production library. */
    fun randomPin(): QuicheRandomPin =
        when (val b = bound) {
            is Bound.Pin -> b
            is Bound.Absent -> throw SimLibraryAbsentException(b.absence)
        }

    /** The key-update hooks, or [SimLibraryAbsentException] in a JVM that runs the production library. */
    fun keyUpdateHooks(): QuicheKeyUpdateHooks =
        when (val b = bound) {
            is Bound.Pin -> b
            is Bound.Absent -> throw SimLibraryAbsentException(b.absence)
        }

    /** Where quiche skips a packet number, or [SimLibraryAbsentException] in a JVM that runs the production library. */
    fun skipPin(): QuicheSkipPin =
        when (val b = bound) {
            is Bound.Pin -> b
            is Bound.Absent -> throw SimLibraryAbsentException(b.absence)
        }

    private sealed interface Bound {
        object Pin : Bound, QuicheRandomPin, QuicheKeyUpdateHooks, QuicheSkipPin {
            override fun tellSkip(next: QuicheSkip) = nTellSkip(next.ordinal)

            override fun setThreadRandomState(state: Long) = nSetThreadRandomState(state)

            override fun clearThreadRandomState() = nClearThreadRandomState()

            override fun setAeadLimits(
                confidentiality: Long,
                integrity: Long,
            ) = nSetAeadLimits(confidentiality, integrity)

            override fun clearAeadLimits() = nClearAeadLimits()

            override fun forceKeyUpdate(conn: Long): Boolean = nForceKeyUpdate(conn)
        }

        class Absent(
            val absence: SimLibraryAbsence,
        ) : Bound
    }

    private fun bind(): Bound {
        val osName = System.getProperty("os.name").lowercase()
        val archName = System.getProperty("os.arch").lowercase()
        val (os, extension) =
            when {
                "linux" in osName -> "linux" to "so"
                "mac" in osName || "darwin" in osName -> "macos" to "dylib"
                else -> return Bound.Absent(SimLibraryAbsence.UnsupportedHost(osName, archName))
            }
        val arch =
            when (archName) {
                "amd64", "x86_64" -> "x64"
                "aarch64", "arm64" -> "arm64"
                else -> return Bound.Absent(SimLibraryAbsence.UnsupportedHost(osName, archName))
            }
        val name = "libquiche_sim_pin.$extension"
        val resource = "META-INF/native/$os-$arch/$name"
        val stream: InputStream =
            QuicheSimLibrary::class.java.classLoader.getResourceAsStream(resource)
                ?: return Bound.Absent(SimLibraryAbsence.NotOnClasspath(resource))
        val directory = Files.createTempDirectory("quiche-sim-pin").toFile().apply { deleteOnExit() }
        val library = File(directory, name).apply { deleteOnExit() }
        stream.use { Files.copy(it, library.toPath(), StandardCopyOption.REPLACE_EXISTING) }
        return try {
            System.load(library.absolutePath)
            // The marker is the first call into the pin library: it fails here if the engine it links is absent.
            nSimBuild()
            Bound.Pin
        } catch (e: UnsatisfiedLinkError) {
            Bound.Absent(SimLibraryAbsence.NotLinked(e))
        }
    }

    @JvmStatic private external fun nSetThreadRandomState(state: Long)

    @JvmStatic private external fun nClearThreadRandomState()

    @JvmStatic private external fun nSimBuild(): Int

    @JvmStatic private external fun nSetAeadLimits(
        confidentiality: Long,
        integrity: Long,
    )

    @JvmStatic private external fun nClearAeadLimits()

    @JvmStatic private external fun nTellSkip(told: Int)

    @JvmStatic private external fun nForceKeyUpdate(conn: Long): Boolean
}
