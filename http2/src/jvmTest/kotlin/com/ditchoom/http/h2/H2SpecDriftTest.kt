package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.h2.testkit.H2SpecFixtures
import com.ditchoom.sansio.CaptureVerdict
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.H2SpecGroup
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The drift check without the tool: a fresh capture equal to the fixture is current; one that differs fails as "fixture stale" and is kept. */
internal class H2SpecDriftTest {
    private val id = CaseId.H2Spec(H2SpecGroup.Http2, "6.7", 1)

    private fun committedFile(of: CaseId.H2Spec = id): PlatformBuffer {
        val src = H2SpecFixtures.fileBytes(H2SpecFixtures.fileName(of))
        val out = BufferFactory.managed().allocate(src.remaining().bytes)
        out.write(src)
        out.resetForRead()
        return out
    }

    private fun run(
        of: CaseId.H2Spec,
        file: PlatformBuffer,
    ) = H2SpecCapture.CaseRun(of, CaptureVerdict.Passed, 1, file)

    /**
     * The committed capture of 6.7/1 rebuilt with one byte of the tool's PING payload changed: a probe the tool changed. It goes through
     * the capture's own writer, so it is a valid file whose only difference is what the tool sent.
     */
    private fun changedProbe(): PlatformBuffer {
        val committed = H2SpecFixtures.fixture(id)
        val connections =
            committed.connections.map { c ->
                val pieces = ArrayList<H2SpecCapture.Piece>()
                for ((i, part) in c.stream().withIndex()) {
                    val bytes = ByteArray(part.remaining()) { part.readByte() }
                    val at = indexOf(bytes, "h2spec".encodeToByteArray())
                    if (at >= 0) bytes[at] = 'H'.code.toByte()
                    pieces += H2SpecCapture.Piece.In(bytes)
                    if (i == 0) Unit
                }
                if (c.finished) pieces += H2SpecCapture.Piece.End
                pieces
            }
        return H2SpecCapture.build(id, committed.verdict, connections, BufferFactory.managed())
    }

    private fun indexOf(
        hay: ByteArray,
        needle: ByteArray,
    ): Int {
        for (i in 0..hay.size - needle.size) if (needle.indices.all { hay[i + it] == needle[it] }) return i
        return -1
    }

    @Test
    fun aFreshCaptureEqualToTheFixtureIsCurrent() {
        assertNull(H2SpecDrift.staleReason(id, committedFile()))
    }

    @Test
    fun aChangedProbeIsStaleAndTheFreshCaptureIsKept() {
        val dir = File.createTempFile("h2spec-fresh", "").also { it.delete() }
        try {
            val e = assertFailsWith<AssertionError> { H2SpecDrift.check(listOf(run(id, changedProbe())), dir) }
            assertTrue(e.message!!.startsWith("fixture stale: 1 case(s)"), e.message)
            assertTrue(id.source in e.message!!, e.message)
            assertTrue(File(dir, H2SpecCapture.fileName(id)).length() > 0, "the fresh capture must be written for the artifact")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aCurrentCaptureWritesNothingAndPasses() {
        val dir = File.createTempFile("h2spec-fresh", "").also { it.delete() }
        H2SpecDrift.check(listOf(run(id, committedFile())), dir)
        assertEquals(false, dir.exists())
    }
}
