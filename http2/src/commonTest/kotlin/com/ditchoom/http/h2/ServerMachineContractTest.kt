package com.ditchoom.http.h2

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.h2.testkit.FrameSeen
import com.ditchoom.http.h2.testkit.H2ServerEngine
import com.ditchoom.http.h2.testkit.Http2ServerMachineContract
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [Http2ServerMachineContract], the contract every HTTP/2 server engine runs, run on this module's server machine. */
internal class ServerMachineContractTest {
    /** The server machine on a scripted link, past the tool's hello. [wrong] picks a reaction to leave out, to prove the contract sees it. */
    private class RigEngine(
        hello: ReadBuffer,
        private val wrong: (Frame) -> Boolean,
        private val deaf: (ByteArray) -> Boolean,
    ) : H2ServerEngine {
        private val rig = ServerRig(hello = ByteArray(hello.remaining()) { hello.readByte() }, respond = Respond.AtEnd("0123456789abcdef"))

        private fun seen(frames: List<Frame>) = frames.filterNot(wrong).map { FrameSeen(it.type, it.flags, it.stream, it.payload.size) }

        override val hello: List<FrameSeen> = seen(rig.frames())

        override fun offer(bytes: ReadBuffer): List<FrameSeen> {
            if (rig.h.isEnded || rig.h.hasRefused) return emptyList()
            val offered = ByteArray(bytes.remaining()) { bytes.readByte() }
            if (deaf(offered)) return emptyList()
            rig.feed(offered)
            return seen(rig.frames())
        }
    }

    private class OnServer(
        private val wrong: (Frame) -> Boolean = { false },
        private val deaf: (ByteArray) -> Boolean = { false },
    ) : Http2ServerMachineContract() {
        override fun engine(hello: ReadBuffer): H2ServerEngine = RigEngine(hello, wrong, deaf)
    }

    @Test
    fun theServerMachineReactsToEveryCaseTheToolPassedAsTheToolSawIt() {
        val failures = OnServer().failures()
        assertEquals(emptyList(), failures)
    }

    @Test
    fun anEngineThatLeavesOutOneReactionFailsExactlyThoseCases() {
        // an engine that never answers a PING with its PONG: the cases whose phases waited for one, and no other
        val failures = OnServer(wrong = { it.type == PING && (it.flags and 1) != 0 }).failures()
        assertTrue(failures.isNotEmpty(), "a missing PONG must be seen")
        assertTrue(failures.all { "frame type 6" in it }, failures.toString())
    }

    @Test
    fun anEngineThatNeverRefusesAFrameFailsTheCasesThatWaitedForTheReset() {
        val failures = OnServer(wrong = { it.type == RST_STREAM }).failures()
        assertTrue(failures.isNotEmpty(), "a missing RST_STREAM must be seen")
        assertTrue(failures.all { "frame type 3" in it }, failures.toString())
    }

    @Test
    fun anEngineWrongAboutOneFrameFailsExactlyTheOneCaseThatSendsIt() {
        // an engine that does not hear a PUSH_PROMISE (it never refuses one): h2spec's 8.2/1 sends the only one
        val failures = OnServer(deaf = { b -> b.size >= 4 && (0 until b.size - 9).any { b[it + 3].toInt() == 5 && it == 0 } }).failures()
        assertEquals(1, failures.size, failures.toString())
        assertTrue("\"8.2\", 1" in failures.single(), failures.single())
    }
}
