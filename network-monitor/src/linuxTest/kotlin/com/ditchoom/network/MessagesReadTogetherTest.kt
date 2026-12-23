package com.ditchoom.network

import kotlin.test.Test
import kotlin.test.assertEquals

/** How many waiting messages one look at the network answers. The first was read before. */
class MessagesReadTogetherTest {
    private fun readsOf(vararg answers: Long): Int {
        var reads = 0
        LinuxNetworkMonitor.readWhatWaits { answers[reads++] }
        return reads
    }

    @Test
    fun everythingThatWaitsIsReadBeforeTheLook() = assertEquals(4, readsOf(48, 1024, 48, -1, 48))

    @Test
    fun aClosedSocketEndsTheReading() = assertEquals(1, readsOf(0, 48))

    @Test
    fun aStormWithoutAPauseIsAnsweredWhileItLasts() {
        var reads = 0
        LinuxNetworkMonitor.readWhatWaits { 48L.also { reads++ } }
        assertEquals(LinuxNetworkMonitor.MESSAGES_AT_ONCE - 1, reads)
    }
}
