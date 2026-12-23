@file:OptIn(InternalDatagramLoopApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertSame

/** A platform without a datagram engine says so, and why, before anything is opened. */
class NoEngineOnWasmHostTests {
    @Test
    fun thisHostSaysThatItHasNoEngineAndWhy() =
        assertSame(NoEngine.WasmHost, assertIs<EngineFound.Unavailable>(DatagramEngines.ofThisHost(BufferFactory.Default)).why)
}
