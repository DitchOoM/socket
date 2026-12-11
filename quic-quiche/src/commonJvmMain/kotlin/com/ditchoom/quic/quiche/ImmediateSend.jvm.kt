@file:OptIn(ExperimentalDatagramApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.SocketAddress
import com.ditchoom.udp.DatagramSendAttempt
import com.ditchoom.udp.DatagramSendError
import com.ditchoom.udp.DatagramSendException
import com.ditchoom.udp.DatagramSendOptions
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.NonSuspendingAddressedSend
import com.ditchoom.udp.NonSuspendingConnectedSend

internal actual fun sendImmediately(
    channel: Any,
    payload: ReadBuffer,
    options: DatagramSendOptions,
): ImmediateSend =
    when (channel) {
        is NonSuspendingConnectedSend -> attemptOf { channel.trySendNow(payload, options) }
        else -> ImmediateSend.MustWait
    }

internal actual fun sendImmediately(
    channel: Any,
    payload: ReadBuffer,
    to: SocketAddress,
    options: DatagramSendOptions,
): ImmediateSend =
    when (channel) {
        is NonSuspendingAddressedSend -> attemptOf { channel.trySendNow(payload, to, options) }
        else -> ImmediateSend.MustWait
    }

private inline fun attemptOf(attempt: () -> DatagramSendAttempt): ImmediateSend =
    try {
        when (attempt()) {
            DatagramSendAttempt.Sent -> ImmediateSend.Sent
            DatagramSendAttempt.WouldWait -> ImmediateSend.MustWait
        }
    } catch (typed: DatagramSendException) {
        ImmediateSend.Failed(typed.error)
    } catch (untyped: Exception) {
        ImmediateSend.Failed(DatagramSendError.Transport(untyped))
    }
