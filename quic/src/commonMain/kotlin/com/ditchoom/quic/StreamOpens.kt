package com.ditchoom.quic

import com.ditchoom.io.Deadline
import com.ditchoom.io.StreamOpen

/** The stream, or what [onNotOpened] makes of why there is none; [onNotOpened] may leave instead. */
inline fun <R, S : R> StreamOpen<S>.getOrElse(onNotOpened: (StreamOpen.NotOpened) -> R): R =
    when (this) {
        is StreamOpen.Opened -> stream
        is StreamOpen.NotOpened -> onNotOpened(this)
    }

/**
 * Opens a bidirectional stream as [QuicConnection.open] does and gives it [priority] before it can send a byte: the priority is
 * handed to the connection ahead of any send the caller makes on the stream, so its first packet is already scheduled by it.
 */
suspend fun QuicConnection.open(
    priority: StreamPriority,
    wait: Deadline = Deadline.UntilClosed,
): StreamOpen<QuicStream> =
    open(wait).also { opened ->
        when (opened) {
            is StreamOpen.Opened -> opened.stream.reprioritize(priority)
            is StreamOpen.NotOpened -> Unit
        }
    }

/** As [open] with a [priority], for a stream this side only sends on. */
suspend fun QuicConnection.openUni(
    priority: StreamPriority,
    wait: Deadline = Deadline.UntilClosed,
): StreamOpen<QuicSendStream> =
    openUni(wait).also { opened ->
        when (opened) {
            is StreamOpen.Opened -> opened.stream.reprioritize(priority)
            is StreamOpen.NotOpened -> Unit
        }
    }
