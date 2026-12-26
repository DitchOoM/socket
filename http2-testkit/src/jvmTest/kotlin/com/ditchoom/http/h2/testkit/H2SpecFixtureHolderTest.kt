package com.ditchoom.http.h2.testkit

import java.util.zip.ZipInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The fixture files in the jar are the source of truth, and the Kotlin holder the platforms that cannot read files embed is generated from them:
 * this fails when they differ, and names what to run.
 */
class H2SpecFixtureHolderTest {
    private fun resource(path: String): ByteArray? =
        H2SpecFixtureHolderTest::class.java.classLoader
            .getResourceAsStream(path)
            ?.use { it.readBytes() }

    private fun bytesOf(buffer: com.ditchoom.buffer.ReadBuffer): ByteArray = ByteArray(buffer.remaining()) { buffer.readByte() }

    @Test
    fun theHolderHoldsTheBytesOfEveryFileAndNoOther() {
        val rerun = "run: python3 -I scripts/conformance/h2spec_fixtures_holder.py"
        for (id in H2SpecFixtures.ids) {
            val name = H2SpecFixtures.fileName(id)
            val file = assertNotNull(resource("fixtures/h2spec/$name"), "fixtures/h2spec/$name is not in the jar")
            assertTrue(file.contentEquals(bytesOf(H2SpecFixtures.fileBytes(name))), "the holder differs from $name; $rerun")
        }
        val listed =
            jarListing()
                .filter {
                    it.startsWith(
                        "fixtures/h2spec/",
                    ) &&
                        it.endsWith(".rec")
                }.map { it.removePrefix("fixtures/h2spec/") }
        assertEquals(
            H2SpecFixtures.ids
                .map {
                    H2SpecFixtures.fileName(it)
                }.sorted(),
            listed.sorted(),
            "files and holder list different cases; $rerun",
        )
    }

    @Test
    fun theNoticeIsInTheJarWhereThePublishedFilesNameIt() {
        val path = "META-INF/third-party/http2-testkit/h2spec.md"
        val notice = assertNotNull(resource(path), "$path is not in the jar")
        assertEquals(
            H2SpecFixtures.NOTICE,
            notice.decodeToString(),
            "the holder's notice differs from THIRD_PARTY_NOTICES/h2spec.md; rerun the holder script",
        )
    }

    private fun jarListing(): List<String> {
        val dir = H2SpecFixtureHolderTest::class.java.classLoader.getResource("fixtures/h2spec")!!
        return when (dir.protocol) {
            "file" ->
                java.io
                    .File(dir.toURI())
                    .walkTopDown()
                    .filter { it.isFile }
                    .map {
                        "fixtures/h2spec/" +
                            it.relativeTo(java.io.File(dir.toURI())).invariantSeparatorsPath
                    }.toList()
            "jar" -> {
                val jar = dir.path.substringAfter("file:").substringBefore("!")
                ZipInputStream(java.io.File(jar).inputStream()).use { zip -> generateSequence { zip.nextEntry }.map { it.name }.toList() }
            }
            else -> error("unexpected ${dir.protocol}")
        }
    }
}
