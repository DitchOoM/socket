@file:OptIn(InternalIoApi::class, ExperimentalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.LossKind
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.SocketOperation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The one decision every engine's failed read goes through: the read ends the socket, or says something of the path (this read only), or
 * waits and asks again. A socket that cannot come back must end: an owner that is told only "wait" waits for ever.
 */
class ReadDecisionTests {
    @Test
    fun aSocketTheSystemTookBackEndsAndSaysSo() {
        val ends =
            assertIs<ReadSays.Ends>(
                DatagramRefusal.LinkRefusal.Broken.Aborted
                    .onARead(),
            )
        assertEquals(LossKind.DestroyedByOs, assertIs<End.Lost>(ends.end(PlatformCode.Errno(57))).why)
    }

    @Test
    fun aSocketThatIsClosedEndsWithTheSystemsNumber() {
        val ends = assertIs<ReadSays.Ends>(DatagramRefusal.LinkRefusal.Closed.onARead())
        val lost = assertIs<End.Lost>(ends.end(PlatformCode.Errno(9)))
        assertEquals(IoFault.CallRejected(SocketOperation.Read, PlatformCode.Errno(9)), assertIs<LossCause.Failed>(lost.cause).failure)
    }

    @Test
    fun anErrorNobodyNamedWaitsAndIsAskedAboutAgain() {
        assertIs<ReadSays.NotNow>(
            DatagramRefusal.LinkRefusal.Broken.Os
                .of(1234)
                .onARead(),
        )
        assertIs<ReadSays.NotNow>(
            DatagramRefusal.LinkRefusal.Broken.Io
                .onARead(),
        )
    }

    @Test
    fun wordOfThePathNeverEndsTheSocket() {
        assertIs<ReadSays.Notice>(
            DatagramRefusal.PeerRefusal.Unreachable.Port
                .onARead(),
        )
        assertIs<ReadSays.Notice>(DatagramRefusal.LinkRefusal.NetworkGone.onARead())
    }
}
