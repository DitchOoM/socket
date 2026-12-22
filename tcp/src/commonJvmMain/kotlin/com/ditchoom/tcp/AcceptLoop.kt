package com.ditchoom.tcp

import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.nio.channels.ClosedChannelException
import kotlin.coroutines.cancellation.CancellationException

/** What one accept found. */
internal sealed interface Accept<out C> {
    /** The listener woke with nothing queued. */
    data object NoneQueued : Accept<Nothing>

    class Connection<out C>(
        val connection: C,
    ) : Accept<C>
}

/**
 * What a listener does with each answer of its accept, apart from the socket it accepts on: a connection is delivered; an accept the
 * system refused for a shortage is told, waits [pause] (a suspension, so the loop thread is free for the other connections) and goes
 * on; a dropped connection is told and goes on at once; any other failure of the listening socket ends the flow, typed by [typed].
 * A closed listener ends the flow quietly, and a cancelled collector closes the listener ([closeBound]) first.
 */
internal class AcceptLoop(
    private val pause: AcceptPause,
    /** The observer hears of a connection the system refused or dropped. */
    private val told: (IOException) -> Unit,
    /** What the listening socket's own failure [e] is, as the flow ends with it. */
    private val typed: (IOException) -> Throwable,
    /** The listener is closed for a cancelled collector: its key dropped too, or the port stays open. */
    private val closeBound: suspend () -> Unit,
) {
    /** Accepts while [isListening]; [accept] answers what the next accept found. */
    suspend fun <C> run(
        isListening: () -> Boolean,
        accept: suspend () -> Accept<C>,
        deliver: suspend (C) -> Unit,
    ) {
        while (isListening()) {
            val connection =
                try {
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
                    // What the system refused this one accept for: told, and the listener goes on; anything else is the listening socket's own.
                    when (acceptRefusal(e)) {
                        AcceptRefusal.Shortage -> {
                            told(e)
                            try {
                                pause.shortage()
                            } catch (cancelled: CancellationException) {
                                closeBound()
                                throw cancelled
                            }
                        }
                        AcceptRefusal.Dropped -> told(e)
                        AcceptRefusal.ListenerFailed -> throw typed(e)
                    }
                    continue
                }
            pause.recovered()
            when (connection) {
                Accept.NoneQueued -> Unit
                is Accept.Connection -> deliver(connection.connection)
            }
        }
    }
}
