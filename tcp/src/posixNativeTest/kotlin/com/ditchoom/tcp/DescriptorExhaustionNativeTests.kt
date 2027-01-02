package com.ditchoom.tcp

import com.ditchoom.io.DescriptorExhaustion
import com.ditchoom.io.DescriptorLimit
import com.ditchoom.io.DescriptorTable
import com.ditchoom.testkit.atDescriptorLimit
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import platform.posix.close
import platform.posix.dup
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail

/**
 * A TCP connect refused for want of a descriptor names that, with the limit, instead of an opaque I/O error. The limit
 * is lowered in this process ([atDescriptorLimit]), so `EMFILE` is forced whatever the runner's `ulimit -n` is.
 *
 * In a test binary that runs every suite in one process, an earlier test's connection can still be torn down
 * (Network.framework closes its descriptor on its own queue), freeing a number under the limit that the connect then
 * takes. So every free number is filled right before each connect; a connect that found one reaches the closed port and
 * is refused, and the next try fills again: the earlier tests' pending closes are finite, and the table ends full.
 */
class DescriptorExhaustionNativeTests {
    @Test
    fun aConnectWithNoDescriptorLeftNamesTheProcessLimit() =
        runTestNoTimeSkipping {
            // A peer that needs no accept: a closed loopback port, so the test's own listener never competes for a
            // descriptor at the limit. Only the connect's socket needs one.
            val closed = PlatformTcpListener.allocate()
            closed.bindLoopback()
            val port = closed.port().number
            closed.close()
            // Warm: a first connect sets up what the platform opens once per process.
            assertIs<TransportFailure.Connect.Refused>(
                assertIs<TransportException>(
                    runCatching {
                        openOrThrow("127.0.0.1", port)
                    }.exceptionOrNull(),
                ).failure,
            )
            val (limit, refused) =
                atDescriptorLimit(spare = 0) { limit ->
                    val fillers = mutableListOf<Int>()
                    var late = 0
                    try {
                        repeat(MAX_LATE_HOLES) {
                            fillFreeDescriptors(fillers)
                            try {
                                openOrThrow("127.0.0.1", port).closeInBackground()
                                fail("a connect to the closed port $port was accepted")
                            } catch (thrown: TransportException) {
                                if (thrown.failure is TransportFailure.Connect.Refused) {
                                    // The connect's socket took a number freed after the fill and reached the closed port.
                                    late++
                                } else {
                                    if (late > 0) println("DescriptorExhaustionNativeTests: $late connects took a late-freed descriptor")
                                    return@atDescriptorLimit limit to thrown
                                }
                            }
                        }
                        fail("$MAX_LATE_HOLES connects at the limit each found a descriptor freed after the table was filled")
                    } finally {
                        fillers.forEach { close(it) }
                    }
                }
            val reason = assertIs<TransportFailure.Connect.DescriptorsExhausted>((refused as? TransportException)?.failure, "$refused")
            assertEquals(DescriptorExhaustion(DescriptorTable.Process, DescriptorLimit.Soft(limit)), reason.exhaustion)
        }

    /** Takes every free descriptor number under the limit, so the next one any code opens fails with `EMFILE`. */
    private fun fillFreeDescriptors(into: MutableList<Int>) {
        while (true) {
            val fd = dup(0)
            if (fd < 0) return
            into += fd
        }
    }

    private companion object {
        const val MAX_LATE_HOLES = 64
    }
}
