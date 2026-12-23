@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.udp

import com.ditchoom.transport.ExperimentalDatagramApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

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
            val bound = boundLoopbackIoUringChannel()
            val got = ArrayList<IoUringDatagramChannelCore.DescriptorUse<Int>>()
            launch {
                got +=
                    bound.channel.withDescriptor {
                        bound.channel.close()
                        cancel()
                        ANSWER
                    }
            }.join()
            assertEquals(listOf<IoUringDatagramChannelCore.DescriptorUse<Int>>(IoUringDatagramChannelCore.DescriptorUse.Ran(ANSWER)), got)
        }

    private companion object {
        const val ANSWER = 7
    }
}
