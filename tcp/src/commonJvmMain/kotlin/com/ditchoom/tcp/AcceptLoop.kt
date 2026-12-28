package com.ditchoom.tcp

import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.nio.channels.ClosedChannelException
import kotlin.coroutines.cancellation.CancellationException

/** What one accept found. */
internal sealed interface Found<out C> {
    /** The listener woke with nothing queued. */
    data object NoneQueued : Found<Nothing>

    class Connection<out C>(
        val connection: C,
    ) : Found<C>
}

/**
 * What a listener does with each answer of its accept, apart from the socket it accepts on: a connection is delivered; an accept the
 * system refused for a shortage is told, waits [pause] (a suspension, so the loop thread is free for the other connections) and goes
 * on; a dropped connection is told and goes on at once; any other failure is told and waits the same growing pause. Only a closed listener ends
 * the flow, quietly, and a cancelled collector closes the listener ([closeBound]) first.
 *
 * An accept that finds a connection queued does not suspend, so after [InlineRun.LONGEST] in a row the collector's thread is given up once. That
 * is before an accept, when no connection is held that a cancel could lose.
 *
 * The connection whose accept was refused for a shortage is the system's to keep or drop. Linux leaves it queued, so the accept after
 * the pause finds it. Darwin's `accept` takes it off the queue before it asks for the descriptor and closes it when there is none:
 * the accept after the pause finds nothing queued and waits on the listener's seat for the next client.
 */
internal class AcceptLoop(
    private val pause: AcceptPause,
    /** The observer hears of a connection the system refused or dropped. */
    private val told: (IOException) -> Unit,
    /** The observer hears what ended the accepting, before the flow fails with it: nothing ends a listener unheard. */
    private val endedBy: (Throwable) -> Unit,
    /** The listener is closed for a cancelled collector: its key dropped too, or the port stays open. */
    private val closeBound: suspend () -> Unit,
) {
    private val inARow = InlineRun()

    /** Accepts while [isListening]; [accept] answers what the next accept found. */
    suspend fun <C> run(
        isListening: () -> Boolean,
        accept: suspend () -> Found<C>,
        deliver: suspend (C) -> Unit,
    ) {
        while (isListening()) {
            val connection =
                try {
                    try {
                        if (inARow.turnDue()) inARow.giveTurn()
                        accept()
                    } catch (e: ClosedChannelException) {
                        break
                    } catch (e: TransportException) {
                        if (e.failure !is TransportFailure.Closed) throw e
                        // A close() ends the flow; a collector cancelled from outside ends it as it always has.
                        currentCoroutineContext().ensureActive()
                        break
                    } catch (e: CancellationException) {
                        closeBound()
                        throw e
                    } catch (e: IOException) {
                        // Whatever the system refused this accept for is told (the name only says what the observer hears) and the listener goes
                        // on: a closed listener ended above, so a listener that fails every accept is never silent and never spinning.
                        when (acceptRefusal(e)) {
                            AcceptRefusal.Shortage, AcceptRefusal.Unnamed -> {
                                told(e)
                                try {
                                    pause.shortage()
                                } catch (cancelled: CancellationException) {
                                    closeBound()
                                    throw cancelled
                                }
                            }
                            AcceptRefusal.Dropped -> told(e)
                        }
                        continue
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (ended: Throwable) {
                    // Not an accept's refusal, which went on above: the accept itself or the telling of a refusal threw.
                    try {
                        endedBy(ended)
                    } catch (untold: Throwable) {
                        ended.addSuppressed(untold)
                    }
                    throw ended
                }
            pause.recovered()
            when (connection) {
                Found.NoneQueued -> Unit
                is Found.Connection -> deliver(connection.connection)
            }
        }
    }
}
