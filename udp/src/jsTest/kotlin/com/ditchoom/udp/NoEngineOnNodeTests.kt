@file:OptIn(InternalDatagramLoopApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertSame

/** A platform without a datagram engine says so, and why, before anything is opened. */
class NoEngineOnNodeTests {
    @Test
    fun thisHostSaysThatItHasNoEngineAndWhy() =
        assertSame(NoEngine.Node, assertIs<EngineFound.Unavailable>(DatagramEngines.ofThisHost(BufferFactory.Default)).why)
}
