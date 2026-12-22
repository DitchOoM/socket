package com.ditchoom.tcp

import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.TransportFailure
import platform.posix.EADDRNOTAVAIL
import platform.posix.EINVAL
import platform.posix.EMFILE
import platform.posix.ENETDOWN
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A refused port probe is a typed failure whatever the errno, with a port named or none. */
class ProbeRefusedTests {
    private val ephemeral = WhileDialing.Binding(LocalPort.Ephemeral)
    private val named = WhileDialing.Binding(LocalPort.At(Port(4242)))

    @Test
    fun aBindThatNamedNoPortIsRefusedWithATypedFailureForEveryErrno() {
        for (errno in 1..106) assertIs<TransportFailure>(probeRefused(ephemeral, errno).failure, "errno $errno")
    }

    @Test
    fun theErrnoIsNamed() {
        assertIs<TransportFailure.Listen.AddressNotLocal>(probeRefused(ephemeral, EADDRNOTAVAIL).failure)
        assertIs<IoFault.CallRejected>(probeRefused(ephemeral, EINVAL).failure)
        assertIs<IoFault.Unmapped>(probeRefused(ephemeral, ENETDOWN).failure)
        for (binding in listOf(ephemeral, named)) {
            assertIs<TransportFailure.Resource.DescriptorsExhausted>(probeRefused(binding, EMFILE).failure)
        }
        assertEquals(Port(4242), assertIs<IoFault.PortUnavailable>(probeRefused(named, ENETDOWN).failure).port)
    }
}
