@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)
@file:MustUseReturnValues

package com.ditchoom.quic

import com.ditchoom.address.Port
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.ConnectionArrival
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.OwnedEnd
import com.ditchoom.transport.Placed
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.ServedOnce
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.Tallied
import com.ditchoom.transport.handled
import com.ditchoom.transport.isDrain
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/**
 * A QUIC connection as its owner holds it: the owner ends it through [QuicConnection.closeAs], so a close the owner asks for
 * is told as the owner's, and what it left undelivered is the connection's own [QuicUnfinished]. Every end may come twice
 * (the app closes the connection while the owner ends it); the connection's close is one close, and a later call
 * answers the same report.
 */
internal class OwnedQuic(
    private val connection: QuicConnection,
    private val owner: ConnectionScope,
    override val at: Where.Link,
    override val onThrow: OnThrow,
    private val onDrain: suspend QuicConnection.() -> Unit,
) : Owned {
    private val placed = AtomicReference<Placed?>(null)

    /** The place this connection holds on its owner, once it has one. */
    fun placed(place: Placed) {
        placed.store(place)
    }

    fun place(): Placed? = placed.load()

    override suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): OwnedEnd {
        if (by.isDrain()) runDrain()
        return connection.closeAs(Shutdown.Graceful(within), CloseAsker.Owner(by), UnfinishedWhy.LimitReached).ownedEnd()
    }

    /**
     * Our own "please move": runs once, right before a drain's graceful end. What it throws is told to the observer
     * ([com.ditchoom.transport.ScopeDrainThrew]) and changes nothing else: the goodbye comes next whatever [onThrow] says.
     */
    private suspend fun runDrain() {
        try {
            connection.onDrain()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            owner.drainThrew(at, t)
        }
    }

    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): OwnedEnd = connection.closeAs(Shutdown.Immediate, CloseAsker.Owner(by), why).ownedEnd()
}

/** An `onDrain` that says nothing: the connection's goodbye alone. */
private val NoDrain: suspend QuicConnection.() -> Unit = {}

private fun ShutdownReport.ownedEnd(): OwnedEnd =
    when (this) {
        ShutdownReport.Clean -> OwnedEnd.Clean
        is ShutdownReport.Incomplete -> OwnedEnd.of(unfinished, unseen)
    }

/** What a connection's facts are named by: the name it was dialled or accepted under, else one made now. */
private fun QuicConnection.linkName(): Where.Link =
    when (val named = (this.withoutInterceptors() as? ObservableQuicLink)?.name) {
        is QuicName.Named -> named.link
        QuicName.Unnamed, null -> LinkNames.next("quic")
    }

/**
 * Takes [connection], which just connected or was accepted, onto this owner: it ends with the owner, and leaves it when it
 * ends by itself. An owner that began to end meanwhile has [connection] closed at once and answers
 * [com.ditchoom.transport.ScopeEnded]; the shutdown never waits for it.
 */
@InternalQuicApi
suspend fun <C : QuicConnection> ConnectionScope.takenOnto(
    connection: C,
    onThrow: OnThrow,
): Outcome<C, ScopeEnded> {
    val owned = OwnedQuic(connection, this, connection.linkName(), onThrow, NoDrain)
    val place = admit(owned) ?: return Outcome.failed(refuse(owned))
    owned.placed(place)
    connection.ownedWith(onThrow)
    val counted = counting(connection)
    connection.onEnded {
        leave(place)
        counted.dispose()
    }
    return Outcome.ok(connection)
}

/** [endpoint]'s sockets and connections counted in this owner's facts, when it tallies them; the handle ends its part. */
private fun ConnectionScope.counting(endpoint: Any): DisposableHandle =
    if (endpoint is Tallied) facts.attach(endpoint) else DisposableHandle { }

/**
 * In the handler of [QuicListener.serve] on a listener an owner holds: the owner `group` chose for this connection. A server whose goodbyes
 * differ for the connections of its own group and of another owner's reads it.
 */
@InternalQuicApi
class ChosenOwner(
    val owner: ConnectionScope,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ChosenOwner>

    override fun toString(): String = "ChosenOwner($owner)"
}

/** The listener [inner], whose observer is [watch], as this owner holds it: its accepted connections are the owner's too, and it closes the socket once they ended. */
@InternalQuicApi
suspend fun <C : QuicConnection> ConnectionScope.listenedOn(
    inner: QuicListener<C>,
    onThrow: OnThrow,
    watch: Watch = config.watch,
): Outcome<QuicListener<C>, ScopeEnded> {
    val listener = OwnedQuicListener(inner, this, onThrow, LinkNames.next("quic-server"), counting(inner), watch)
    val place = admit(listener) ?: return Outcome.failed(refuse(listener))
    listener.placed(place)
    return Outcome.ok(listener)
}

/**
 * A bound listener whose accepted connections belong to the owner that bound it. Ending it stops accepting, waits for the
 * connections it accepted to end (the owner ends them, in parallel, newest first), and then closes the socket; an
 * immediate end closes everything at once.
 */
internal class OwnedQuicListener<out C : QuicConnection>(
    private val inner: QuicListener<C>,
    private val scope: ConnectionScope,
    override val onThrow: OnThrow,
    override val at: Where.Link,
    /** Ends this listener's part in its owner's tallies once the listener closed. */
    private val counted: DisposableHandle,
    private val watch: Watch,
) : QuicListener<C>,
    Owned {
    private val placed = AtomicReference<Placed?>(null)
    private val live = AtomicInt(0)
    private val closing = AtomicReference(false)
    private val noneLeft = CompletableDeferred<Unit>()
    private val served = ServedOnce()

    fun placed(place: Placed) {
        placed.store(place)
    }

    override val port: Port get() = inner.port

    override suspend fun accept(wait: Deadline): QuicAccept<C> {
        served.served()
        // One deadline over every connection an ending owner refused.
        val clock = scope.config.clocks.monotonic
        val until = WaitEnd.of(wait.toDuration(), clock)
        while (true) {
            when (val next = inner.accept(until.deadline(clock))) {
                QuicAccept.StoppedAccepting, QuicAccept.DeadlinePassed -> return next
                is QuicAccept.Accepted -> if (adopted(next.connection, scope, onThrow, NoDrain)) return next
            }
        }
    }

    override suspend fun serve(
        group: (ConnectionArrival) -> ConnectionScope,
        onDrain: suspend C.() -> Unit,
        handler: suspend C.() -> Unit,
    ) {
        served.served()
        val numbers = AtomicLong(0L)
        val own = scope
        val ownThrow = this.onThrow
        inner.serve {
            val connection = this
            val at = connection.linkName()
            val chosen = group(ConnectionArrival(numbers.fetchAndAdd(1L), at, own))
            val throws = if (chosen === own) ownThrow else chosen.onThrow
            if (this@OwnedQuicListener.adopted(connection, chosen, throws, { connection.onDrain() }, at)) {
                try {
                    // As a value through withContext, which hands back a copy of a throw where kotlinx recovers stack traces.
                    withContext(ChosenOwner(chosen)) {
                        handled(threw = { Result.failure(it) }) { Result.success(handler()) }
                    }.getOrThrow()
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    // A throw out of a handler cuts its connection as the owner says: the default, a close with an error, is the library's.
                    if (throws == OnThrow.Finish) {
                        // The throw that follows is the answer.
                        val _ = connection.closeAs(Shutdown.Graceful(), CloseAsker.App, UnfinishedWhy.Immediate)
                    }
                    throw t
                }
            }
        }
    }

    /** [connection] is [owner]'s; false when the owner already ended, and the connection was closed. */
    private suspend fun adopted(
        connection: QuicConnection,
        owner: ConnectionScope,
        throws: OnThrow,
        onDrain: suspend QuicConnection.() -> Unit,
        at: Where.Link = connection.linkName(),
    ): Boolean {
        live.addAndFetch(1).let { }
        val owned = OwnedQuic(connection, owner, at, throws, onDrain)
        val place = owner.admit(owned)
        if (place == null) {
            owner.refuse(owned)
            connection.onEnded { left() }
            return false
        }
        owned.placed(place)
        connection.ownedWith(throws)
        connection.onEnded {
            owner.leave(place)
            left()
        }
        return true
    }

    private fun left() {
        if (live.addAndFetch(-1) == 0 && closing.load()) noneLeft.complete(Unit)
    }

    override suspend fun stopAccepting() {
        neverServedIfSo()
        inner.stopAccepting()
    }

    private fun neverServedIfSo() = served.ended(watch, at) { port }

    override suspend fun closeAll(): ShutdownReport = inner.closeAll()

    override suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): OwnedEnd {
        neverServedIfSo()
        inner.stopAccepting()
        closing.store(true)
        if (live.load() == 0) noneLeft.complete(Unit)
        // The owner ends the connections itself, in parallel; the socket closes after the last of them.
        noneLeft.await()
        val left = withContext(NonCancellable) { inner.closeAll() }
        counted.dispose()
        return left.ownedEnd()
    }

    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): OwnedEnd {
        neverServedIfSo()
        val left = withContext(NonCancellable) { inner.closeAll() }
        counted.dispose()
        return left.ownedEnd()
    }

    override fun toString(): String = "OwnedQuicListener($inner)"
}
