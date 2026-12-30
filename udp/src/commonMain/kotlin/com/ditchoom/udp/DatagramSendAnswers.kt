package com.ditchoom.udp

import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.DatagramSendError

/** What a send that did not go out for this reason answers: a drop for what is about the moment or the path, a failure for the rest. */
internal fun DatagramSendError.answer(): DatagramSend =
    when (this) {
        is DatagramSendError.TooLarge -> DatagramSend.Dropped.TooBig
        DatagramSendError.WouldBlock -> DatagramSend.Dropped.Full
        is DatagramSendError.Unreachable, DatagramSendError.PortUnreachable -> DatagramSend.Dropped.Unreachable
        is DatagramSendError.Fault -> DatagramSend.Failed(this)
    }
