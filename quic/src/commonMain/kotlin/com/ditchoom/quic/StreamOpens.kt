@file:MustUseReturnValues

package com.ditchoom.quic

import com.ditchoom.io.Deadline
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.outcome.Outcome

/**
 * Opens a bidirectional stream as [QuicConnection.open] does and gives it [priority] before it can send a byte: the priority is
 * handed to the connection ahead of any send the caller makes on the stream, so its first packet is already scheduled by it.
 */
suspend fun QuicConnection.open(
    priority: StreamPriority,
    wait: Deadline = Deadline.UntilClosed,
): Outcome<QuicStream, StreamNotOpened> = open(wait).also { it.fold({ stream -> stream.reprioritize(priority) }, { }) }

/** As [open] with a [priority], for a stream this side only sends on. */
suspend fun QuicConnection.openUni(
    priority: StreamPriority,
    wait: Deadline = Deadline.UntilClosed,
): Outcome<QuicSendStream, StreamNotOpened> = openUni(wait).also { it.fold({ stream -> stream.reprioritize(priority) }, { }) }
