@file:OptIn(InternalIoApi::class, ExperimentalDatagramApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.SeatedDescriptor
import com.ditchoom.io.loop.edge.awaitDescriptorClosesEnded
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A socket whose channel cannot be made leaves the count of open sockets. */
class LinuxUdpOpenSeatTests {
    @Test
    fun aBindWhoseChannelCannotBeMadeLeavesTheCountOfOpenSockets() =
        runBlocking {
            awaitDescriptorClosesEnded() // those of earlier tests
            val before = SeatedDescriptor.heldNow
            assertFailsWith<IllegalStateException> { UdpSocket.bind(BindTo.loopback(LocalPort.Ephemeral), bufferFactory = NoMemoryKind) }
            assertEquals(before, SeatedDescriptor.heldNow)
        }

    private object NoMemoryKind : BufferFactory by BufferFactory.deterministic() {
        override val allocatesNativeMemory: Boolean get() = error("the factory cannot say what memory it gives")
    }
}
