@file:OptIn(RecordsRealBytes::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What the v5 file adds to v4: the `SYNTHETIC` label and the five provenance lines of a conformance fixture, with the guards of that label. */
class RecordingFileV5Tests {
    private val memory = FileTestMemory()
    private val peer = Where.Session("h2-server/1")

    private val provenance =
        Provenance(
            ConformanceCase("h2spec", "CaseId.H2Spec(H2SpecGroup.Http2, \"8.1.2\", 1)"),
            ConformanceTool(
                "h2spec",
                "v2.6.0",
                "70ac2294010887f48b18e2d64f5cccd48421fad1",
                "157ee0de702e01ad40e752dbf074b366027e550c8e7504f9450da2809e279318",
            ),
            Licence("MIT", "third-party/h2spec/LICENSE"),
            "h2-frames",
            CaptureVerdict.Passed,
        )
    private val connections = Connections.of(RecordedConnection(peer, "h2-server/1", Origin.Unknown))
    private val loopback = ConformanceEnds.loopback("127.0.0.1:41000", "127.0.0.1:41001")

    private fun capture(text: String): Recorder<FromStart> {
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val part = memory.allocate(text.length.bytes)
        part.writeText(text)
        part.resetForRead()
        recorder.add(Nanos(10), LayerEvent(peer, CallParts("tcp/read", listOf(1L), listOf(byteSegmentsOfChunk(part)))))
        return recorder
    }

    private fun synthetic(text: String = "PRI * HTTP/2.0"): PlatformBuffer {
        val recorder = capture(text)
        val file = recorder.recording().recordConformance(memory, connections, provenance, loopback)
        recorder.release()
        return file
    }

    private fun read(file: ReadBuffer): ReadBack = RecordingFile.read(file, memory)

    private fun copyOf(
        from: ReadBuffer,
        length: Int = from.limit(),
        change: (Int, Byte) -> Byte = { _, b -> b },
    ): PlatformBuffer {
        val out = memory.allocate(maxOf(length, 1).bytes)
        for (i in 0 until length) out.writeByte(change(i, from[i]))
        out.resetForRead()
        return out
    }

    @Test
    fun aSyntheticFileSaysWhereItsBytesCameFromAndComesBack() {
        val file = synthetic()
        val head = file.slice(0, 420).readText(420).lines()
        assertEquals("socket-recording v10 SYNTHETIC test tools only, no user data", head[0])
        assertEquals("began unknown", head[1])
        assertEquals("case h2spec CaseId.H2Spec(H2SpecGroup.Http2, \"8.1.2\", 1)", head[2])
        assertEquals("tool h2spec v2.6.0 commit 70ac2294010887f48b18e2d64f5cccd48421fad1 sha256 ${provenance.tool.sha256}", head[3])
        assertEquals("licence MIT notice third-party/h2spec/LICENSE", head[4])
        assertEquals("plays-at h2-frames", head[5])
        assertEquals("verdict-at-capture passed", head[6])
        assertEquals("connections 1", head[7])
        assertEquals("connection h2-server/1 unknown", head[8])
        val back = assertIs<ReadBack.Replayable>(read(file))
        assertEquals(RecordingLabel.Synthetic, back.label)
        assertEquals(ToolSource.Named(provenance), back.provenance)
        assertEquals(Began.Unknown, back.began)
        // A read-back file written again is the same file.
        val again = back.encode(memory)
        assertEquals(file.limit(), again.limit())
        for (i in 0 until file.limit()) assertEquals(file[i], again[i], "byte $i")
        again.freeNativeMemory()
        back.release()
        file.freeNativeMemory()
        memory.assertNoneLive()
    }

    @Test
    fun everyCutAndEveryChangedByteOfASyntheticFileIsRefused() {
        val file = synthetic()
        for (length in 0 until file.limit()) {
            val cut = copyOf(file, length)
            assertIs<ReadBack.Unreadable>(read(cut), "cut at $length")
            cut.freeNativeMemory()
        }
        for (at in 0 until file.limit()) {
            val changed = copyOf(file) { i, b -> if (i == at) (b.toInt() xor 1).toByte() else b }
            assertIs<ReadBack.Unreadable>(read(changed), "byte $at changed")
            changed.freeNativeMemory()
        }
        file.freeNativeMemory()
        memory.assertNoneLive()
    }

    @Test
    fun aV4FileIsRefusedByName() {
        val file = synthetic()
        val v4 =
            copyOf(file) { i, b ->
                if (i ==
                    "socket-recording v".length
                ) {
                    '4'.code.toByte()
                } else if (i == "socket-recording v".length + 1) {
                    ' '.code.toByte()
                } else {
                    b
                }
            }
        val failure = assertIs<ReadBack.Unreadable>(read(v4)).failure
        assertEquals("4", assertIs<ReadFailure.UnknownVersion>(failure).found)
        assertEquals("UnknownVersion(4, reads v5 to v10)", "$failure")
        v4.freeNativeMemory()
        file.freeNativeMemory()
    }

    @Test
    fun guardOne_onlyRecordConformanceWritesTheLabel() {
        val recorder = capture("x")
        assertFailsWith<SyntheticRefused> {
            recorder.recording().toReadBack(memory, connections, Began.Unknown, RecordingLabel.Synthetic)
        }
        // The file of real bytes never carries the lines of a synthetic one, and a synthetic file never goes without them.
        val real = recorder.recording().encode(memory, connections, Began.Unknown, RealBytesOnCi.Allow)
        assertEquals("socket-recording v10 REAL-BYTES do not share", real.slice(0, 44).readText(44))
        assertTrue(!real.slice(0, 100).readText(100).contains("\ncase "))
        real.freeNativeMemory()
        recorder.release()
        memory.assertNoneLive()
    }

    @Test
    fun guardTwo_aRealNetworkOnEitherEndIsRefused() {
        assertEquals(
            "RealNetworkRefused(the tool end is not a loopback address)",
            "${assertFailsWith<RealNetworkRefused> { ConformanceEnds.loopback("10.0.0.5:5000", "127.0.0.1") }}",
        )
        assertEquals(
            "RealNetworkRefused(the server end is not a loopback address)",
            "${assertFailsWith<RealNetworkRefused> { ConformanceEnds.loopback("127.0.0.1", "example.com:443") }}",
        )
        assertFailsWith<RealNetworkRefused> { ConformanceEnds.loopback("127.0.0.1", "192.168.1.9:80") }
        assertFailsWith<RealNetworkRefused> { ConformanceEnds.loopback("127.0.0.1.evil.test", "127.0.0.1") }
        assertFailsWith<RealNetworkRefused> { ConformanceEnds.loopback("127.0.0", "127.0.0.1") }
        ConformanceEnds.loopback("localhost", "[::1]:8080")
        ConformanceEnds.loopback("127.9.9.9:1", "::1")
        // A connection that names an address is a real one too.
        val recorder = capture("x")
        val named = Connections.of(RecordedConnection(peer, "h2-server/1", Origin.At("127.0.0.1:41001")))
        assertFailsWith<SyntheticRefused> { recorder.recording().recordConformance(memory, named, provenance, loopback) }
        recorder.release()
        memory.assertNoneLive()
    }

    @Test
    fun guardThree_theScrubberRunsAndMustFindNothing() {
        for (secret in listOf("GET / HTTP/1.1\r\nAuthorization: Basic dXNlcjpwdw==\r\n", "cookie: session=88f1", "x Bearer 3f9c2a")) {
            val recorder = capture(secret)
            assertFailsWith<SyntheticRefused>(secret) { recorder.recording().recordConformance(memory, connections, provenance, loopback) }
            recorder.release()
        }
        memory.assertNoneLive()
    }

    @Test
    fun theReaderRefusesWhatTheWriterWouldNot() {
        val five = provenance.lines()
        val syn = "socket-recording v5 SYNTHETIC test tools only, no user data\n"
        val real = "socket-recording v5 REAL-BYTES do not share\n"
        val tail = "connections 0\nfacts 0 bytes 0\ncut none\n---\n"
        val files =
            mapOf(
                "synthetic without its lines" to "${syn}began unknown\n$tail",
                "real bytes with the lines" to "${real}began unknown\n$five$tail",
                "synthetic with a wall clock" to "${syn}began 1766000000000\n$five$tail",
                "synthetic naming an address" to
                    "${syn}began unknown\n${five}connections 1\nconnection h2-server/1 at 127.0.0.1:1\nfacts 0 bytes 0\ncut none\n---\n",
                "a verdict nobody says" to "${syn}began unknown\n${five.replace("passed", "fine")}$tail",
                "a tool line cut short" to "${syn}began unknown\n${five.replace(" sha256 ${provenance.tool.sha256}", "")}$tail",
            )
        for ((name, text) in files) {
            val file = withBody(text)
            assertIs<ReadFailure.Damaged>(assertIs<ReadBack.Unreadable>(read(file), name).failure, name)
            file.freeNativeMemory()
        }
        // Whole and right: the same lines with nothing wrong are read.
        val ok = withBody("${syn}began unknown\n${five}connections 0\nfacts 0 bytes 0\ncut none\n---\n")
        assertEquals(RecordingLabel.Synthetic, assertIs<ReadBack.Replayable>(read(ok)).label)
        ok.freeNativeMemory()
        memory.assertNoneLive()
    }

    @Test
    fun partsOfProvenanceAreWordsOrHex() {
        assertFailsWith<ProvenanceInvalid> { Licence("MIT license", "x") }
        assertFailsWith<ProvenanceInvalid> { ConformanceTool("h2spec", "v2", "xyz", provenance.tool.sha256) }
        assertFailsWith<ProvenanceInvalid> { ConformanceTool("h2spec", "v2", "70ac2294", "157ee0de") }
        assertFailsWith<ProvenanceInvalid> { ConformanceCase("h2spec", "two\nlines") }
        assertFailsWith<ProvenanceInvalid> {
            Provenance(
                provenance.case,
                provenance.tool,
                provenance.licence,
                "two words",
                CaptureVerdict.Failed,
            )
        }
    }

    private fun withBody(text: String): PlatformBuffer {
        val out = memory.allocate((text.length + 12).bytes)
        out.writeText(text)
        var hash = RecordingWriter.FNV_BASIS
        for (i in 0 until out.position()) hash = RecordingWriter.fold(hash, out[i].toInt())
        for (i in 0 until 8) out.writeByte(((hash ushr (8 * i)) and 0xff).toByte())
        out.writeText("END\n")
        out.resetForRead()
        return out
    }
}
