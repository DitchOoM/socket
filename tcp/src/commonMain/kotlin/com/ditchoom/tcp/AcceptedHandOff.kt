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
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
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
 * called for it, as no connection ever reached it and a handler given a dead one could only race its close. A cancellation
 * passes up, and so does an exhausted descriptor table, which is the listener's own: it ends the server as it always has.
 * [typed] turns a platform's raw exception into the typed one the observer and the exhaustion check read.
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
        val failure = typed(e)
        if (failure is TransportException &&
            (
                failure.failure is TransportFailure.Resource.DescriptorsExhausted ||
                    failure.failure is TransportFailure.Connect.DescriptorsExhausted
            )
        ) {
            throw failure
        }
        watch.tell { AcceptFailed(remotePort, acceptEnd(failure), Where.Server(serverPort())) }
        null
    }

/** A handshake that did not finish within its bound: the listener refuses its connection and goes on. */
private object HandshakeTimedOut : RuntimeException("the handshake did not finish in time") {
    private fun readResolve(): Any = HandshakeTimedOut
}

/**
 * Accepted connections as they finish their TLS handshakes, with the one rule about who owns what: **every connection is
 * closed by whoever fails to hand it on.**
 *
 * - [acceptEach] gives each accepted connection ([Raw]) to the function it is passed; one past [maxPending] handshakes in
 *   flight is closed by [closeRaw] unread.
 * - Each handshake runs on its own coroutine, which always begins ([Begins.Always]): a flow collected and cancelled between an accept
 *   and that coroutine's first dispatch must still run [handshake], which closes what it was given, or nobody would.
 * - [handshake] owns its [Raw] from the call: on any failure, cancellation included, it has closed everything of it. A
 *   failure other than a cancellation is reported by [refused] and the listener goes on.
 * - What a handshake produced is sent on a channel that closes every socket it did not deliver: one buffered when the
 *   collection is cancelled, one whose receive was cancelled as it resumed, one whose send was refused.
 */
@OptIn(ExperimentalAtomicApi::class, InternalSocketApi::class, InternalIoApi::class, ExperimentalSansIoApi::class)
internal fun <Raw> handshakenFlow(
    maxPending: Int,
    timeout: Duration,
    clock: Clock,
    acceptEach: suspend (deliver: (Raw) -> Unit) -> Unit,
    closeRaw: (Raw) -> Unit,
    handshake: suspend (Raw) -> TcpConnection,
    refused: (Raw, TransportException) -> Unit,
): Flow<TcpConnection> =
    flow {
        coroutineScope {
            val owner = this
            val ready =
                Channel<TcpConnection>(Channel.BUFFERED) { undelivered ->
                    owner.startOwed(takeOnce(undelivered) { it.close() }, begins = Begins.WhileActive, work = { }) { }
                }
            val pending = AtomicInt(0)
            val accepting =
                launch {
                    val handshakes = this
                    acceptEach { raw ->
                        if (pending.addAndFetch(1) > maxPending) {
                            pending.addAndFetch(-1).let { }
                            closeRaw(raw)
                        } else {
                            handshakes.startOwed(begins = Begins.Always, work = {
                                val socket =
                                    try {
                                        // A cancel or the timeout as the handshake returns drops its socket: it is closed here.
                                        heldUntilReturned<TcpConnection, TcpConnection>({ it.close() }) { hold ->
                                            clock.within(timeout, { throw HandshakeTimedOut }) { handshake(raw).also { hold(it) } }
                                        }
                                    } catch (e: HandshakeTimedOut) {
                                        refused(raw, TransportException(TlsFault.HandshakeTimedOut(timeout)))
                                        return@startOwed
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Throwable) {
                                        refused(
                                            raw,
                                            (e as? TransportException)?.takeIf { it.failure is TransportFailure.Tls }
                                                ?: TransportException(
                                                    TlsFault.HandshakeFailed(PlatformDetail.of(e.message)),
                                                    e,
                                                ),
                                        )
                                        return@startOwed
                                    }
                                ready.send(socket)
                            }) { pending.addAndFetch(-1).let { } }
                        }
                    }
                }
            accepting.invokeOnCompletion { ready.close() }
            try {
                ready.handOnEach { handOff(it) }
            } finally {
                accepting.cancel()
                ready.cancel()
            }
        }
    }
