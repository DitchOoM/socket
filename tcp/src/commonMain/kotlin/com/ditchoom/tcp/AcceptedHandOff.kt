package com.ditchoom.tcp

import com.ditchoom.io.Begins
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.heldUntilReturned
import com.ditchoom.io.startOwed
import com.ditchoom.io.takeOnce
import com.ditchoom.io.within
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell
import com.ditchoom.transport.AcceptFailed
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.acceptEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Duration

/**
 * Emits [accepted], closing it if its collection is cancelled meanwhile: `emit` refuses a value once the collecting
 * coroutine is cancelled, before any collector holds it, and nobody else ever will. A collection cancelled after the
 * collector received it ends that socket's handling too, so it is closed the same way.
 */
internal suspend fun FlowCollector<TcpConnection>.handOff(accepted: TcpConnection) {
    try {
        emit(accepted)
    } catch (e: CancellationException) {
        if (!currentCoroutineContext().isActive) withContext(NonCancellable) { accepted.close() }
        throw e
    }
}

/**
 * Hands on each connection that comes, with [handOn], until the channel is closed. A receive that finds one queued does not suspend, so after
 * [InlineRun.LONGEST] in a row the collector's thread is given up once, when no connection is held that a cancel could lose.
 */
internal suspend inline fun <T> ReceiveChannel<T>.handOnEach(handOn: (T) -> Unit) {
    val inARow = InlineRun()
    for (next in this) {
        handOn(next)
        if (inARow.turnDue()) inARow.giveTurn()
    }
}

/**
 * Prepares one accepted connection with [prepare] (its options, its seat on a loop, its wrapper), and answers it, or null
 * when preparing it failed: **a failure that belongs to one connection ends that connection only.** [prepare] has closed
 * what it was given, the observer is told [AcceptFailed], and the listener goes on with the next accept; the handler is never
 * called for it, as no connection ever reached it and a handler given a dead one could only race its close. That holds for a
 * shortage of descriptors or memory too: it passes, as it does for a refused accept, and closing this connection gives back what it had. Only a
 * cancellation passes up. [typed] turns a platform's raw exception into the typed one the observer reads.
 */
@OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)
internal inline fun <T : Any> TcpConfig.preparingAccepted(
    remotePort: Int,
    serverPort: () -> Int,
    typed: (Exception) -> Exception = { it },
    prepare: () -> T,
): T? =
    try {
        prepare()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        watch.tell { AcceptFailed(remotePort, acceptEnd(typed(e)), Where.Server(serverPort())) }
        null
    }

/** An accepted connection of [handshakenFlow] whose handshake runs as [shaking]. */
internal open class AcceptedClient(
    from: ClientKey,
) : HandshakingClient(from) {
    /** Set by the accepting side as the handshake starts, and read by it alone. */
    lateinit var shaking: Job
}

/** A handshake that did not finish within its bound: the listener refuses its connection and goes on. */
private object HandshakeTimedOut : RuntimeException("the handshake did not finish in time") {
    private fun readResolve(): Any = HandshakeTimedOut
}

/**
 * Accepted connections as they finish their TLS handshakes, with the one rule about who owns what: **every connection is
 * closed by whoever fails to hand it on.**
 *
 * - [acceptEach] gives each accepted connection ([Raw]) to the function it is passed. With [maxPending] handshakes in flight
 *   [HandshakePlaces] says who makes room: a handshake that does is cancelled, and a newcomer that finds none is closed by [closeRaw] unread.
 *   [turnedAway] hears how many, a few words for a flood; none of them is told to [refused].
 * - Each handshake runs on its own coroutine, which always begins ([Begins.Always]): a flow collected and cancelled between an accept
 *   and that coroutine's first dispatch must still run [handshake], which closes what it was given, or nobody would.
 * - [handshake] owns its [Raw] from the call: on any failure, cancellation included, it has closed everything of it. A
 *   failure other than a cancellation is reported by [refused] and the listener goes on.
 * - What a handshake produced is sent on a channel that closes every socket it did not deliver: one buffered when the
 *   collection is cancelled, one whose receive was cancelled as it resumed, one whose send was refused.
 */
@OptIn(InternalSocketApi::class, InternalIoApi::class, ExperimentalSansIoApi::class)
internal fun <Raw : AcceptedClient> handshakenFlow(
    maxPending: Int,
    timeout: Duration,
    clock: Clock,
    acceptEach: suspend (deliver: (Raw) -> Unit) -> Unit,
    closeRaw: (Raw) -> Unit,
    handshake: suspend (Raw) -> TcpConnection,
    refused: (Raw, TransportException) -> Unit,
    turnedAway: (count: Int) -> Unit,
): Flow<TcpConnection> =
    flow {
        coroutineScope {
            val owner = this
            val ready =
                Channel<TcpConnection>(Channel.BUFFERED) { undelivered ->
                    owner.startOwed(takeOnce(undelivered) { it.close() }, begins = Begins.WhileActive, work = { }) { }
                }
            val places = HandshakePlaces<Raw>(maxPending, turnedAway)
            val accepting =
                launch {
                    val handshakes = this
                    val shakes = { raw: Raw ->
                        raw.shaking =
                            handshakes.startOwed(begins = Begins.Always, work = {
                                val socket =
                                    try {
                                        // A cancel or the timeout as the handshake returns drops its socket: it is closed here.
                                        heldUntilReturned<TcpConnection, TcpConnection>({ it.close() }) { hold ->
                                            clock.within(timeout, { throw HandshakeTimedOut }) { handshake(raw).also { hold(it) } }
                                        }
                                    } catch (e: HandshakeTimedOut) {
                                        if (!raw.wasTurnedAway()) refused(raw, TransportException(TlsFault.HandshakeTimedOut(timeout)))
                                        return@startOwed
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Throwable) {
                                        if (!raw.wasTurnedAway()) refused(raw, asRefusal(e))
                                        return@startOwed
                                    }
                                // From here it keeps its place until the collector has it. Turned away just before, it is closed.
                                if (raw.finished()) ready.send(socket) else socket.abort()
                            }) { places.leave(raw) }
                    }
                    acceptEach { raw ->
                        when (val admitted = places.admit(raw)) {
                            Admission.Placed -> shakes(raw)
                            is Admission.InPlaceOf -> {
                                admitted.turnedAway.shaking.cancel()
                                shakes(raw)
                            }
                            Admission.NoRoom -> closeRaw(raw)
                        }
                    }
                }
            accepting.invokeOnCompletion { ready.close() }
            try {
                ready.handOnEach { handOff(it) }
            } finally {
                accepting.cancel()
                ready.cancel()
                places.ended()
            }
        }
    }

/** What a handshake threw, as the refusal the observer is told. */
private fun asRefusal(e: Throwable): TransportException =
    (e as? TransportException)?.takeIf { it.failure is TransportFailure.Tls }
        ?: TransportException(TlsFault.HandshakeFailed(PlatformDetail.of(e.message)), e)
