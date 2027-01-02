@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.udp

import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * A caller that is the last one out of a closed channel releases it, on another thread. Cancelled meanwhile, it still gets what its
 * call made: the way back from that thread does not raise its cancellation in place of the answer. Close and cancel come from inside
 * the call, so the order is the test's.
 */
@OptIn(ExperimentalDatagramApi::class)
class LastOutOfAClosedChannelTests {
    @Test
    fun aCancelledCallerGetsWhatItsCallMade() =
        runBlocking {
            val bound = boundLoopbackPosixChannel()
            val got = ArrayList<PosixUdpDatagramChannel.DescriptorUse<Int>>()
            launch {
                got +=
                    bound.channel.withDescriptor {
                        bound.channel.close()
                        cancel()
                        ANSWER
                    }
            }.join()
            assertEquals(listOf<PosixUdpDatagramChannel.DescriptorUse<Int>>(PosixUdpDatagramChannel.DescriptorUse.Ran(ANSWER)), got)
            assertFalse(isOpenDescriptor(bound.fd), "the last one out released the descriptor")
        }

    private companion object {
        const val ANSWER = 7
    }
}
