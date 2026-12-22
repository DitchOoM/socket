package com.ditchoom.http.h2.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.H2SpecGroup
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** What a peer replaying a fixture does as the server answers: the frame pacer plays on a server whose bytes changed; a byte pacer does not. */
class FramePacerTest {
    // 5.1/11: a GET that the server answers (HEADERS, DATA, DATA), then a DATA frame on the closed stream.
    private val connection = H2SpecFixtures.fixture(CaseId.H2Spec(H2SpecGroup.Http2, "5.1", 11)).connections.single()

    private fun frame(
        type: Int,
        flags: Int,
        stream: Int,
        payload: Int,
    ): ReadBuffer {
        val out: PlatformBuffer = BufferFactory.managed().allocate((9 + payload).bytes)
        out.writeByte(((payload shr 16) and 0xFF).toByte())
        out.writeByte(((payload shr 8) and 0xFF).toByte())
        out.writeByte((payload and 0xFF).toByte())
        out.writeByte(type.toByte())
        out.writeByte(flags.toByte())
        out.writeByte(0)
        out.writeByte(0)
        out.writeByte(((stream shr 8) and 0xFF).toByte())
        out.writeByte((stream and 0xFF).toByte())
        repeat(payload) { out.writeByte(0) }
        out.resetForRead()
        return out
    }

    /** The server's hello as it was captured (its SETTINGS, a WINDOW_UPDATE, the ACK of the tool's SETTINGS), with a SETTINGS of [settingsValues] values (6 bytes each): ours may grow. */
    private fun hello(settingsValues: Int): List<ReadBuffer> =
        listOf(frame(4, 0, 0, 6 * settingsValues), frame(8, 0, 0, 4), frame(4, 1, 0, 0))

    private fun responseHeaders() = frame(1, 4, 1, 3)

    @Test
    fun theFirstPhaseWaitsForTheServersHelloAndNoMore() {
        val pacer = FramePacer(connection)
        assertEquals(FramePacer.Released.Waiting, pacer.release(), "nothing was sent by the server yet")
        hello(1).forEach { pacer.offer(it) }
        assertIs<FramePacer.Released.Send>(pacer.release())
    }

    @Test
    fun theSecondPhaseWaitsForTheFrameTheToolWaitedFor() {
        val pacer = FramePacer(connection)
        hello(1).forEach { pacer.offer(it) }
        assertIs<FramePacer.Released.Send>(pacer.release())
        assertEquals(FramePacer.Released.Waiting, pacer.release(), "the response is not here")
        pacer.offer(responseHeaders())
        assertIs<FramePacer.Released.Send>(pacer.release())
        assertEquals(true, pacer.done)
    }

    @Test
    fun aServerThatGrewItsSettingsPrefaceStillPlaysByFrames() {
        val pacer = FramePacer(connection)
        // two more values than the capture's: 12 more bytes before the first frame of the answer
        hello(3).forEach { pacer.offer(it) }
        assertIs<FramePacer.Released.Send>(pacer.release())
        assertEquals(FramePacer.Released.Waiting, pacer.release(), "the extra bytes of the preface must not stand in for the response")
        pacer.offer(responseHeaders())
        assertIs<FramePacer.Released.Send>(pacer.release())
    }

    @Test
    fun theFramesMayComeInAnyChunking() {
        val pacer = FramePacer(connection)
        hello(1).forEach { f -> while (f.hasRemaining()) pacer.offer(oneByte(f.readByte())) }
        assertIs<FramePacer.Released.Send>(pacer.release())
        val response = responseHeaders()
        repeat(8) {
            pacer.offer(oneByte(response.readByte()))
            assertEquals(FramePacer.Released.Waiting, pacer.release(), "a part of the frame's header is not the frame")
        }
        pacer.offer(oneByte(response.readByte()))
        assertIs<FramePacer.Released.Send>(pacer.release(), "the header says what the frame is")
    }

    private fun oneByte(b: Byte): ReadBuffer =
        BufferFactory.managed().allocate(1.bytes).also {
            it.writeByte(b)
            it.resetForRead()
        }

    @Test
    fun theBytePacerBaselineIsReleasedEarlyByTheSamePrefaceGrowth() {
        // the red the frame pacer exists to avoid: a pacer that releases a phase once the capture's byte count has been written
        val hello = connection.serverFrames.take(3)
        val awaited = connection.phases[0].awaits.first()
        val pacer = BytePacer(releaseSecondAt = hello.sumOf { it.wireBytes } + awaited.wireBytes)
        // our server's SETTINGS grew by some values since the capture: as many bytes as the response frame takes
        pacer.offer(frame(4, 0, 0, hello[0].length + 6 * ((awaited.wireBytes + 5) / 6)))
        pacer.offer(frame(8, 0, 0, 4))
        pacer.offer(frame(4, 1, 0, 0))
        assertEquals(true, pacer.releasedSecond, "the byte pacer released the second phase before the response frame was written")
    }

    private class BytePacer(
        private val releaseSecondAt: Int,
    ) {
        private var bytes = 0
        val releasedSecond get() = bytes >= releaseSecondAt

        fun offer(b: ReadBuffer) {
            bytes += b.remaining()
        }
    }
}

// PROBE, never merged: a change in one common test, as an ordinary push has.
// PROBE, second change.
// PROBE, third change.
