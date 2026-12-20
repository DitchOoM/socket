package com.ditchoom.udp

import com.ditchoom.io.datagram.DatagramSend

/**
 * What a send that did not go out comes to on the never-waiting [com.ditchoom.io.datagram.Datagrams] surface.
 *
 * Four reasons are drops, and a drop is an answer, not a failure: [DatagramSendError.TooLarge] (too big),
 * [DatagramSendError.WouldBlock] (full), and [DatagramSendError.Unreachable] and [DatagramSendError.PortUnreachable] (the path is
 * gone). Every other reason says something is wrong with this socket or this request, not with the moment, so it stays the typed
 * [DatagramSendException]: a refused source address, a permission refusal, an OS or platform error, a transport failure.
 */
internal fun DatagramSendError.dropOrThrow(): DatagramSend =
    when (this) {
        is DatagramSendError.TooLarge -> DatagramSend.Dropped.TooBig
        DatagramSendError.WouldBlock -> DatagramSend.Dropped.Full
        is DatagramSendError.Unreachable, DatagramSendError.PortUnreachable -> DatagramSend.Dropped.PathGone
        is DatagramSendError.NotPermitted,
        is DatagramSendError.SourceAddressUnavailable,
        is DatagramSendError.OsError,
        is DatagramSendError.PlatformError,
        is DatagramSendError.Transport,
        -> throw DatagramSendException(this)
    }
