package com.ditchoom.udp

import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.DatagramSendError
import kotlin.test.assertIs

/** The fault [send] answers, which must be a failure and neither a drop nor a throw. */
internal inline fun failed(
    message: String = "the send must be refused",
    send: () -> DatagramSend,
): DatagramSendError.Fault = assertIs<DatagramSend.Failed>(send(), message).error
