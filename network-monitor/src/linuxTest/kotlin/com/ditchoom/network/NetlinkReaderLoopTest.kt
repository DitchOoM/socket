package com.ditchoom.network

import platform.posix.EAGAIN
import platform.posix.EINTR
import platform.posix.ENOBUFS
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The reader's own loop, driven by a script for its waits and its reads: what one delivery of messages costs in looks at the network.
 * A look re-resolves routes, links and addresses, so a link that comes up with dozens of messages must be answered by one.
 */
class NetlinkReaderLoopTest {
    /** One answer of `recv`: the bytes read, or -1 and the errno it left. */
    private class Read(
        val bytes: Long,
        val errno: Int = 0,
    )

    private val message = Read(48)
    private val nothingLeft = Read(-1, EAGAIN)

    /** Runs the reader over [reads], one wait that finds the socket readable while any is left; answers how many looks it took. */
    private fun looksFor(vararg reads: Read): Int {
        var next = 0
        var looks = 0
        LinuxNetworkMonitor.listenWhile(
            isActive = { true },
            wait = { if (next < reads.size) LinuxNetworkMonitor.Waited.Readable else LinuxNetworkMonitor.Waited.Ended },
            receive = { reads[next++].bytes },
            receiveErrno = { reads[next - 1].errno },
            resolve = { looks++ },
        )
        return looks
    }

    @Test
    fun aBurstOfMessagesIsAnsweredByOneLook() = assertEquals(1, looksFor(message, message, message, message, nothingLeft))

    @Test
    fun eachBurstIsAnsweredByOneLook() = assertEquals(2, looksFor(message, message, message, nothingLeft, message, message, nothingLeft))

    @Test
    fun aMessageThatComesAloneIsAnsweredByOneLook() = assertEquals(1, looksFor(message, nothingLeft))

    @Test
    fun aReadThatFindsNothingIsNoDelivery() = assertEquals(0, looksFor(nothingLeft, Read(-1, EINTR)))

    @Test
    fun lostMessagesAreOneDeliveryAndTheReaderGoesOn() = assertEquals(2, looksFor(Read(-1, ENOBUFS), nothingLeft, message, nothingLeft))

    @Test
    fun aClosedSocketEndsTheReaderWithoutALook() = assertEquals(0, looksFor(Read(0), message, nothingLeft))

    @Test
    fun anErrorOfTheSocketEndsTheReaderWithoutALook() = assertEquals(0, looksFor(Read(-1, 9), message, nothingLeft))

    @Test
    fun aWaitThatWasInterruptedWaitsAgain() {
        var waits = 0
        var looks = 0
        LinuxNetworkMonitor.listenWhile(
            isActive = { true },
            wait = {
                when (waits++) {
                    0 -> LinuxNetworkMonitor.Waited.Interrupted
                    1 -> LinuxNetworkMonitor.Waited.Readable
                    else -> LinuxNetworkMonitor.Waited.Ended
                }
            },
            receive = { 48 },
            receiveErrno = { 0 },
            resolve = { looks++ },
        )
        assertEquals(1, looks)
        assertEquals(3, waits)
    }
}
