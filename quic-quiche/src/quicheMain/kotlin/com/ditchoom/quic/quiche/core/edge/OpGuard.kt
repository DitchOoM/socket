package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.appThrow
import com.ditchoom.io.containedAppThrow
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.quiche.core.sched.Caught
import com.ditchoom.quic.quiche.core.stream.SendRefusal
import com.ditchoom.quic.quiche.core.udp.Thrown
import kotlinx.coroutines.Runnable

/**
 * The operation-tier containment site: what one operation's attempt throws, an `Error` of the app's own memory or codec too, fails that
 * operation's caller through [failed] and nothing else. The machine's own failure (out of memory) goes on to the loop after the caller was
 * told: nobody else would, as the attempt had taken the caller from where it waited.
 */
internal inline fun guarded(
    failed: (Exception) -> Unit,
    body: () -> Unit,
) {
    try {
        body()
    } catch (failure: Throwable) {
        failed(appThrow(failure))
        containedAppThrow(failure).let { }
    }
}

/**
 * Runs [body], the caller's own block on a connection: the close it meets once the connection ended ([ended]) is the
 * end's, which the next operation reports, so it does not fail [body]'s own caller; anything else it throws does.
 */
internal inline fun outlivingTheEnd(
    ended: () -> Boolean,
    body: () -> Unit,
) {
    try {
        body()
    } catch (closed: QuicCloseException) {
        if (!ended()) raise(Raised.Thrown(closed), QuicCloseCircumstance.Ended)
    }
}

/**
 * What an accept [take]s, or the connection's end as it is told now: the queues of [this] were closed with what was known of the peer as the
 * connection ended, and the connect's check of the server may have passed since.
 */
internal inline fun <T> EdgeState.accepting(take: () -> T): T =
    try {
        take()
    } catch (closed: QuicCloseException) {
        when (val now = end()) {
            is EdgeEnd.Ended -> raise(Raised.ConnEnded(now.end), QuicCloseCircumstance.Ended)
            is EdgeEnd.Open -> rethrownUnchanged(closed)
        }
    }

/**
 * The handler-tier containment site: runs [body], a stream handler of the application's; whatever it throws, `Error`
 * included, reaches [failed], which decides how far it goes by its tier and answers in [body]'s place, and nothing
 * propagates out of here.
 */
internal inline fun <R> handlerCode(
    failed: (Throwable) -> R,
    body: () -> R,
): R =
    try {
        body()
    } catch (failure: Throwable) {
        failed(failure)
    }

/**
 * The stream-block containment site: runs [body], a stream block or handler of the application's. What it throws,
 * cancellation included, is told to [thrown] first, which does what the owner's rule asks (reset the stream, finish it, cut the
 * connection) and answers whether the throw goes on; one that does is rethrown unchanged.
 */
internal suspend inline fun streamCode(
    thrown: suspend (Throwable) -> Boolean,
    body: suspend () -> Unit,
) {
    try {
        body()
    } catch (failure: Throwable) {
        if (thrown(failure)) rethrownUnchanged(failure)
    }
}

/** [streamCode] for a block that answers a value: the throw always goes on, after [thrown] did what the owner's rule asks. */
internal suspend inline fun <R> streamCodeThrough(
    thrown: suspend (Throwable) -> Unit,
    body: suspend () -> R,
): R =
    try {
        body()
    } catch (failure: Throwable) {
        thrown(failure)
        rethrownUnchanged(failure)
    }

/**
 * The pool-tier containment site, which a handler pool runs every step and its observation sink under: what [code]
 * throws, `Error` included, is caught and answered, so the pool thread goes on.
 */
internal fun poolContained(code: Runnable): Caught =
    try {
        code.run()
        Caught.Clean
    } catch (failure: Throwable) {
        Caught.Threw(Thrown(failure))
    }

/**
 * Runs [body], the caller's own encoder writing into memory it was lent; whatever [body] throws gives that memory back
 * with [freed] first and leaves unchanged.
 */
internal inline fun <R> freedIfThrown(
    freed: () -> Unit,
    body: () -> R,
): R =
    try {
        body()
    } catch (failure: Throwable) {
        freed()
        rethrownUnchanged(failure)
    }

/**
 * Runs [body], which is the caller's own code (a codec, a link); what it throws is turned into the answer by [failed], an `Error` too: a loop has
 * the connections of others. Only the machine's own failure goes on ([containedAppThrow]).
 */
internal inline fun <R> userCode(
    failed: (Exception) -> R,
    body: () -> R,
): R =
    try {
        body()
    } catch (failure: Throwable) {
        failed(containedAppThrow(failure))
    }

/** The failure a refused stream send is: past the close point, or after the end. */
internal fun SendRefusal.raised(): Raised =
    when (this) {
        is SendRefusal.PastClose -> Raised.PastClose(end)
        is SendRefusal.Ended -> Raised.ConnEnded(end)
    }
