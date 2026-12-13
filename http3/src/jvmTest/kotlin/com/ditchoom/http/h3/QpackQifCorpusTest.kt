package com.ditchoom.http.h3

import com.ditchoom.sansio.testkit.conformance.CaseId
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Every encoded file of the QPACK offline-interop corpus (github.com/qpackers/qifs at [QIFS_COMMIT]) decoded and compared
 * with its .qif: all encoders (ls-qpack, nghttp3, F5, proxygen, qthingey, quinn), all table sizes, blocked-stream limits
 * and ack modes, the facebook and netbsd header lists. JVM only: the corpus is read from the checkout the build fetches
 * (`fetchQifs` in build.gradle.kts, the `qifs.dir` property), and Kotlin/Native and JS tests load no resources. The files the
 * common table carries as data ([QpackQifConformanceTest]) are among them.
 */
class QpackQifCorpusTest {
    private val root: File =
        System.getProperty("qifs.dir")?.let { File(it) }
            ?: error("qifs.dir is not set: run this through the :http3:jvmTest task, which fetches the corpus (fetchQifs)")

    private fun expectedFor(
        encoder: String,
        file: String,
    ): List<List<String>>? {
        if (encoder == "errors") return null
        val stem = file.substringBefore(".out")
        if (stem == "examples") return appendixBLists
        return parseQif(File(root, "qifs/$stem.qif").readText())
    }

    @Test
    fun everyFileOfTheCorpusDecodesToItsHeaderLists() {
        val failures = ArrayList<String>()
        val perEncoder = sortedMapOf<String, Int>()
        val ids = qifAllFiles.filterIsInstance<CaseId.Qif>()
        for (id in ids) {
            val dir =
                if (id.encoder ==
                    "errors"
                ) {
                    "encoded/errors"
                } else {
                    "encoded/qpack-05" + (if (id.encoder.isEmpty()) "" else "/${id.encoder}")
                }
            val bytes = File(root, "$dir/${id.file}").readBytes()
            val observed = decodeQifFile(bytes, QifConfig.of(id.file), expectedFor(id.encoder, id.file))
            val want: QifVerdict? = if (id.encoder == "errors") qifErrorVerdicts.getValue(id.file) else null
            val ok =
                if (want != null) observed == want else observed is QifVerdict.Decoded
            if (!ok) failures += "${id.source}: $observed" + (want?.let { ", expected $it" } ?: "")
            perEncoder.merge(id.encoder.ifEmpty { "(draft)" }, 1, Int::plus)
        }
        println("qifs ${ids.size} files decoded: $perEncoder; ${failures.size} failing")
        assertTrue(failures.isEmpty(), "${failures.size} of ${ids.size} corpus files:\n" + failures.joinToString("\n"))
    }
}
