@file:OptIn(InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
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
    policy: Deadline = writePolicy,
): Outcome<Unit> {
    val sends = scopedSends
    var sent = sends.sendNow(bytes, policy)
    if (sent !== Unit && sent !is Failure) sent = sends.sendWaiting(sent, bytes, policy)
    return if (sent is Failure) Outcome.failed(sent) else Outcome.Ok
}

/**
 * Sends the lent bytes of a read in place, as an echo or a proxy does (`readEach { send(this) }`): every remaining byte of
 * [lent], moved past; no copy of this function's own. They are still lent: valid only while the read's block runs.
 */
suspend inline fun ByteOut.send(
    lent: Lent,
    policy: Deadline = writePolicy,
): Outcome<Unit> = send(lent.unguarded(), policy)

/** [value] as [encoder] writes it, sent as [send] sends bytes. What [encoder] throws is thrown unchanged, with nothing sent. */
suspend inline fun <T> ByteOut.send(
    value: T,
    encoder: Encoder<T>,
    policy: Deadline = writePolicy,
): Outcome<Unit> {
    val sends = scopedSends
    val bytes = sends.valueNow(value, encoder)
    if (bytes is PlatformBuffer) {
        var sent = sends.sendNow(bytes, policy)
        if (sent !== Unit && sent !is Failure) sent = sends.sendWaiting(sent, bytes, policy)
        if (sent is Failure) return Outcome.failed(sent)
        sends.sendDone(bytes)
        return Outcome.Ok
    }
    val sent = if (bytes === Unit || bytes is Failure) bytes else sends.valueWaiting(value, encoder, policy)
    return if (sent is Failure) Outcome.failed(sent) else Outcome.Ok
}
