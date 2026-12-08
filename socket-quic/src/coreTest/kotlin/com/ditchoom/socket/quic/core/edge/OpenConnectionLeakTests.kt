package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlin.test.Test

/**
 * What an open connection holds for its streams once they have ended, read while it is still open: a stream table that lets
 * go of finished streams, read buffers and send chunks back from where they came, parked readers and open leases gone.
 * A close frees everything, so no count taken after one shows a stream a connection kept. Each test runs one ending of a
 * stream on both ends of one client and server connection, many times, and waits by condition until the counts settle;
 * both ends must then hold a fixed, small amount that does not grow from the first thousand streams to the second.
 */
class OpenConnectionLeakTests {
    @Test
    fun dataAndFinTakenByOneReadLeaveNothingHeld() = runOpen(OpenEndings.oneRead())

    @Test
    fun aFinInALaterPacketThanTheDataLeavesNothingHeld() = runOpen(OpenEndings.finLater)

    @Test
    fun aReadThatKeepsBytesAndALaterReadThatTakesThemLeaveNothingHeld() = runOpen(OpenEndings.keepThenTake)

    @Test
    fun receiveWithADecoderLeavesNothingHeld() = runOpen(OpenEndings.decoder)

    @Test
    fun readEachLeavesNothingHeld() = runOpen(OpenEndings.each)

    @Test
    fun theDeprecatedReadLeavesNothingHeld() = runOpen(OpenEndings.deprecatedRead)

    @Test
    fun aHandlerThatReturnsWithUnreadBytesLeavesNothingHeld() = runOpen(OpenEndings.handlerReturnsUnread)

    @Test
    fun aPeerResetMidDataSeenByTheClientLeavesNothingHeld() = runOpen(OpenEndings.peerResetSeenByClient)

    @Test
    fun aPeerResetMidDataSeenByTheServerLeavesNothingHeld() = runOpen(OpenEndings.peerResetSeenByServer)

    @Test
    fun ourResetLeavesNothingHeld() = runOpen(OpenEndings.ourReset)

    @Test
    fun ourStopOfReadingLeavesNothingHeld() = runOpen(OpenEndings.ourStop())

    @Test
    fun aCallerCancelledWhileParkedInReadLeavesNothingHeld() = runOpen(OpenEndings.cancelledInRead)

    @Test
    fun aCallerCancelledWhileParkedInSendLeavesNothingHeld() = runOpen(OpenEndings.cancelledInSend(), each = 200)

    @Test
    fun aReadDeadlinePassedLeavesNothingHeld() = runOpen(OpenEndings.deadlinePassed)

    @Test
    fun unidirectionalStreamsBothWaysLeaveNothingHeld() = runOpen(OpenEndings.unidirectional)

    @Test
    fun aStreamOpenedAndNeverUsedThenAbortedLeavesNothingHeld() = runOpen(OpenEndings.neverUsedAborted())

    @Test
    fun aStreamOpenedAndNeverUsedThenClosedByTheBlockFormLeavesNothingHeld() = runOpen(OpenEndings.neverUsedInBlock)

    /**
     * A stream the caller drops without a read or a close is the caller's to close: openStream says the connection resets
     * it only when the connection's block ends, so its table entry is kept by design. What must hold is that the read
     * buffers do not grow, and that closing the dropped streams lets every count settle while the connection stays open.
     */
    @Test
    fun aDroppedStreamIsKeptUntilItsCallerClosesItAndThenLeavesNothingHeld() =
        recordedBlocking {
            openPair(OpenEndings.dropped) { run, idle ->
                run.drive(0, DROPPED)
                val dropped = run.settle("$DROPPED dropped streams", idle)
                println("OPEN-LEAK dropped streams: $DROPPED dropped, still held: $dropped")
                val kept = run.kept()
                kotlin.test.assertEquals(DROPPED, kept.size, "the streams the run dropped")
                kept.forEach {
                    it.send.finish()
                    it.receive.stop(QuicAppErrorCode(77))
                }
                val closed = run.settle("the dropped streams closed", idle)
                kotlin.test.assertEquals(0, closed.client?.streams, "client entries after the callers closed their streams")
            }
        }

    private companion object {
        const val DROPPED = 300
    }
}
