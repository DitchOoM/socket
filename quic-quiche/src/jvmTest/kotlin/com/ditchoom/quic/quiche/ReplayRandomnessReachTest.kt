package com.ditchoom.quic.quiche

import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.RandomSource
import com.ditchoom.sansio.SystemEntropy
import java.io.File
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What a replay may replace is a sans-io machine's `RandomSource` (`@ReplaysRandomness`). QUIC draws every id, token and key from
 * `SystemEntropy`, which has no way in, so no replay can reach it. Proven on the compiled classes: none of this engine's, and none of
 * the sans-io classes that carry a replay's values, name each other, and the source the QUIC code draws from takes no source.
 */
@OptIn(InternalSansIoApi::class)
class ReplayRandomnessReachTest {
    private val replaysRandomness = "com/ditchoom/sansio/ReplaysRandomness".toByteArray()
    private val randomSource = "com/ditchoom/sansio/RandomSource".toByteArray()

    @Test
    fun noQuicClassNamesTheReplayInjection() {
        val named = classesNaming(codeOf(Class.forName("com.ditchoom.quic.quiche.SystemEntropyKt")), replaysRandomness, randomSource)
        assertEquals(emptyList(), named, "a QUIC class names RandomSource or ReplaysRandomness")
    }

    @Test
    fun theScanSeesTheInjectionWhereItIsMeant() {
        // The positive control: the sans-io contract does hold the injection, so an empty result above is the scan finding none.
        val named = classesNaming(codeOf(RandomSource::class.java), replaysRandomness, randomSource)
        assertTrue(named.isNotEmpty(), "the scan found no class that names RandomSource in sans-io")
    }

    @Test
    fun theSourceQuicDrawsFromTakesNoSource() {
        val methods = SystemEntropy::class.java.declaredMethods + SystemEntropy.Companion::class.java.declaredMethods
        val taking = methods.filter { m -> m.parameterTypes.any { it == RandomSource::class.java } }
        assertEquals(emptyList(), taking.map { it.toGenericString() }, "an entropy draw that takes a RandomSource")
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
