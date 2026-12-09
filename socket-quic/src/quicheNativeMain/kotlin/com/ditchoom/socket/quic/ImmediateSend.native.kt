@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.socket.quic

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.socket.udp.DatagramSendOptions
import com.ditchoom.socket.udp.ExperimentalDatagramApi
import com.ditchoom.socket.udp.SocketAddress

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
