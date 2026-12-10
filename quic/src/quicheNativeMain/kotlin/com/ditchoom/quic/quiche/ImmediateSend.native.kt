@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.SocketAddress
import com.ditchoom.udp.DatagramSendOptions

/** The native channels complete a send through their own completion, never in place. */
internal actual fun sendImmediately(
    channel: Any,
    payload: ReadBuffer,
    options: DatagramSendOptions,
): ImmediateSend = ImmediateSend.MustWait

internal actual fun sendImmediately(
    channel: Any,
    payload: ReadBuffer,
    to: SocketAddress,
    options: DatagramSendOptions,
): ImmediateSend = ImmediateSend.MustWait
