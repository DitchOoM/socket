package com.ditchoom.udp

import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.DatagramSendError
import com.ditchoom.io.datagram.SourceAddressRejection
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a send answers for each reason it did not go out: every one is a result, and none is thrown. */
class SendAnswersTests {
    @Test
    fun whatIsAboutTheMomentOrThePathIsADrop() {
        assertEquals<DatagramSend>(DatagramSend.Dropped.TooBig, DatagramSendError.TooLarge(1_500.bytes, 1_200.bytes).answer())
        assertEquals<DatagramSend>(DatagramSend.Dropped.Full, DatagramSendError.WouldBlock.answer())
        assertEquals<DatagramSend>(DatagramSend.Dropped.Unreachable, DatagramSendError.Unreachable(65).answer())
        assertEquals<DatagramSend>(DatagramSend.Dropped.Unreachable, DatagramSendError.PortUnreachable.answer())
    }

    @Test
    fun aFaultIsAFailureThatCarriesItsReason() {
        val faults =
            listOf(
                DatagramSendError.NotPermitted(1),
                DatagramSendError.BroadcastRefused,
                DatagramSendError.SourceAddressUnavailable("192.0.2.1", SourceAddressRejection.WrongFamily),
                DatagramSendError.OsError(22),
                DatagramSendError.PlatformError(2, 7),
                DatagramSendError.Transport(IllegalStateException("the socket broke")),
            )
        for (fault in faults) assertEquals(fault, failed { fault.answer() })
    }
}
