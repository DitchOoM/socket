package com.ditchoom.tcp

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.RandomSource
import java.io.File
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What a replay may replace is a sans-io machine's `RandomSource` (`@ReplaysRandomness`). The TCP and TLS classes (the JSSE engine's
 * handler, the contexts, the record parser) draw their randomness from the JDK's own `SecureRandom` and never name the injection, so no
 * replay can put a value into a handshake. Proven on the compiled classes, with a positive control that the scan finds the injection
 * where it is meant to be.
 */
@OptIn(ExperimentalSansIoApi::class)
class ReplayRandomnessReachTcpTest {
    private val replaysRandomness = "com/ditchoom/sansio/ReplaysRandomness".toByteArray()
    private val randomSource = "com/ditchoom/sansio/RandomSource".toByteArray()

    @Test
    fun noTlsClassNamesTheReplayInjection() {
        val named = classesNaming(codeOf(JvmTlsHandler::class.java), replaysRandomness, randomSource)
        assertEquals(emptyList(), named, "a TCP or TLS class names RandomSource or ReplaysRandomness")
    }

    @Test
    fun theScanSeesTheInjectionWhereItIsMeant() {
        // The positive control: the sans-io contract does hold the injection, so an empty result above is the scan finding none.
        val named = classesNaming(codeOf(RandomSource::class.java), replaysRandomness, randomSource)
        assertTrue(named.isNotEmpty(), "the scan found no class that names RandomSource in sans-io")
    }

    private fun codeOf(type: Class<*>): File =
        File(
            type.protectionDomain.codeSource.location
                .toURI(),
        )

    /** The class files under [root] (a directory or a jar) whose bytes contain any of [names], by class name. */
    private fun classesNaming(
        root: File,
        vararg names: ByteArray,
    ): List<String> {
        val found = mutableListOf<String>()

        fun check(
            name: String,
            bytes: ByteArray,
        ) {
            if (names.any { contains(bytes, it) }) found += name
        }
        if (root.isDirectory) {
            root
                .walkTopDown()
                .filter {
                    it.isFile &&
                        it.name.endsWith(
                            ".class",
                        )
                }.forEach { check(it.relativeTo(root).path, it.readBytes()) }
        } else {
            ZipFile(root).use { zip ->
                zip
                    .entries()
                    .asSequence()
                    .filter {
                        it.name.endsWith(
                            ".class",
                        )
                    }.forEach { check(it.name, zip.getInputStream(it).readBytes()) }
            }
        }
        return found.sorted()
    }

    private fun contains(
        haystack: ByteArray,
        needle: ByteArray,
    ): Boolean {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }
}
