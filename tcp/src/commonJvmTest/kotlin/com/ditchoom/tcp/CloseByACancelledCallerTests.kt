package com.ditchoom.tcp

import com.ditchoom.tcp.internal.nio.util.aClose
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.nio.channels.ServerSocketChannel
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A channel's close returns to a caller that is already cancelled: what that caller does after it (tell the loop to drop the key) is done. */
class CloseByACancelledCallerTests {
    @Test
    fun theCallerGoesOnOnceTheChannelIsClosed() =
        runBlocking {
            val channel = ServerSocketChannel.open()
            var wentOn = false
            launch(start = CoroutineStart.UNDISPATCHED) {
                cancel()
                channel.aClose()
                wentOn = true
            }.join()
            assertFalse(channel.isOpen)
            assertTrue(wentOn, "the close raised the caller's cancellation once the channel was closed")
        }
}
