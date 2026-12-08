@file:OptIn(InternalSocketApi::class)

package com.ditchoom.socket

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome

/**
 * Sends every remaining byte of [bytes], waiting while the peer takes none. They are borrowed until this returns, and their
 * position moves past what was sent. Safe from any number of coroutines: each call's bytes go out whole.
 *
 * The failure is the [com.ditchoom.outcome.End] the link came to, or [com.ditchoom.outcome.DeadlinePassed] once [policy]'s
 * bound passed, which closes the link: part of [bytes] may have gone.
 */
suspend inline fun ByteOut.send(
    bytes: ReadBuffer,
    policy: WritePolicy = writePolicy,
): Outcome<Unit> {
    val sends = scopedSends
    var sent = sends.sendNow(bytes, policy)
    if (sent !== Unit && sent !is Failure) sent = sends.sendWaiting(sent, bytes, policy)
    return if (sent is Failure) Outcome.failed(sent) else Outcome.Ok
}

/** [value] as [encoder] writes it, sent as [send] sends bytes. What [encoder] throws is thrown unchanged, with nothing sent. */
suspend inline fun <T> ByteOut.send(
    value: T,
    encoder: Encoder<T>,
    policy: WritePolicy = writePolicy,
): Outcome<Unit> {
    val sends = scopedSends
    val bytes = sends.encoded(value, encoder)
    var sent = sends.sendNow(bytes, policy)
    if (sent !== Unit && sent !is Failure) sent = sends.sendWaiting(sent, bytes, policy)
    if (sent is Failure) return Outcome.failed(sent)
    sends.sendDone(bytes)
    return Outcome.Ok
}
