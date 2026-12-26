@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.SeatedDescriptor
import com.ditchoom.io.loop.edge.awaitDescriptorClosesEnded
import com.ditchoom.testkit.atDescriptorLimit
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import platform.posix.close
import platform.posix.dup
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * One descriptor is free: the socket takes it, and its loop gets none. The shared loops are the process's, so this meets a group without any
 * loop when it is the first test of its process; later it finds a loop that runs, which serves the socket.
 */
class LinuxNoLoopLeftTests {
    private suspend fun leavesNothing(open: suspend () -> Unit): Throwable? {
        awaitDescriptorClosesEnded()
        val before = SeatedDescriptor.heldNow
        return atDescriptorLimit(spare = 1) {
            val thrown = runCatching { open() }.exceptionOrNull()
            awaitDescriptorClosesEnded()
            assertEquals(before, SeatedDescriptor.heldNow, "a socket nobody closes, after $thrown")
            val spare = dup(0)
            assertTrue(spare >= 0, "the descriptor was not given back, after $thrown")
            close(spare)
            thrown
        }
    }

    @Test
    fun aDialIsToldTheShortageOrServedByALoopThatRuns() =
        runTestNoTimeSkipping {
            val failure = assertIs<TransportException>(leavesNothing { openOrThrow("127.0.0.1", 9) }).failure
            assertTrue(failure is TransportFailure.Connect.DescriptorsExhausted || failure is TransportFailure.Connect.Refused, "$failure")
        }

    @Test
    fun aBindIsToldTheShortageOrServedByALoopThatRuns() =
        runTestNoTimeSkipping {
            val thrown =
                leavesNothing {
                    val server = PlatformTcpListener.allocate()
                    server.bindLoopback()
                    server.close()
                }
            if (thrown != null) {
                val failure = assertIs<TransportException>(thrown).failure
                assertIs<TransportFailure.Resource.DescriptorsExhausted>(failure, "$thrown")
            }
        }
}
