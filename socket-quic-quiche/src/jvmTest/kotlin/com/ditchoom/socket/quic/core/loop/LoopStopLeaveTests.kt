package com.ditchoom.socket.quic.core.loop

import com.ditchoom.socket.quic.core.observe.LoopEnd
import com.ditchoom.socket.quic.core.testing.ConnRig
import com.ditchoom.socket.quic.core.testing.FakeIo
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlinx.coroutines.Runnable
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A loop that stops hands each connection on it to its release once, whatever closing its socket threw: the release is
 * what completes the connection's close.
 */
class LoopStopLeaveTests {
    @Test
    fun aLoopWhosePassThrewHandsItsConnectionToItsReleaseThoughItsSocketsCloseThrew() =
        recordedBlocking { leavesOnce(LoopEnd.PassFailed(IllegalStateException("planted in a pass")), "a pass threw") }

    @Test
    fun aLoopClosedWithItsConnectionOpenHandsItToItsReleaseThoughItsSocketsCloseThrew() =
        recordedBlocking { leavesOnce(LoopEnd.Closed, "its set closed it") }

    private fun leavesOnce(
        end: LoopEnd,
        situation: String,
    ) {
        val left = AtomicInteger()
        val io = FakeIo().apply { closeThrows = IllegalStateException("planted in a close") }
        val rig = ConnRig(io = io, onLeft = Runnable { left.incrementAndGet() })
        rig.pass(0)
        rig.loop.stopHere(end)
        assertEquals(1, io.closes, "the stop closed the socket")
        assertEquals(
            1,
            left.get(),
            "the loop stopped ($situation) and its socket's close threw: the connection was never handed to its release",
        )
    }
}
