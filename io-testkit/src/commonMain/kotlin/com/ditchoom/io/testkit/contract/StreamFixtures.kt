package com.ditchoom.io.testkit.contract

import com.ditchoom.io.Arrival
import com.ditchoom.io.BidiStream
import com.ditchoom.io.BidiStreams
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.ResettableSendStream
import com.ditchoom.io.SendStream
import com.ditchoom.io.StoppableReceiveStream
import com.ditchoom.io.StreamCode
import com.ditchoom.io.UniStreams
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlin.reflect.KClass

/**
 * What a stream contract is given to test an engine: one fresh fixture per call, made by the engine's own code. A third-party
 * engine runs the same suites by passing its own factory (the contract suites of every layer take one).
 */
fun interface ContractFactory<out R> {
    /** A fresh fixture, in the state its contract names. */
    suspend fun create(): R

    /**
     * The test is over: returns only once every connection and listener this factory made has CLOSED (awaited, not begun). A suite
     * calls it at the end of each of its tests, however the test ends, so the next test starts from nothing left over. A factory whose
     * fixtures end themselves keeps this one.
     */
    suspend fun dispose() {}
}

/** A factory of [T]s made from this factory's fixtures; disposing it disposes this one, so what the fixtures hold is closed too. */
fun <S, T> ContractFactory<S>.map(transform: suspend (S) -> T): ContractFactory<T> {
    val source = this
    return object : ContractFactory<T> {
        override suspend fun create(): T = transform(source.create())

        override suspend fun dispose() = source.dispose()
    }
}

/** How one end of a pair is closed by what carries it (its connection, its session, the tunnel), beside `closeWrite`. */
class PairClose(
    /** The close that lets what was written arrive. */
    val gracefully: suspend () -> Unit,
    /** The end that waits for nothing: an abort, a reset. */
    val atOnce: suspend () -> Unit,
)

/** Two ends of one bidirectional stream: what [left] writes [right] reads, and the other way round. */
class BidiPair(
    val left: BidiStream,
    val right: BidiStream,
    /** Closes [left]'s side of the carrier. */
    val leftClose: PairClose,
)

/**
 * Two ends of one stream of a carrier that resets a single stream: [left] and [right] are both ends, and [code] makes this
 * carrier's code for a number.
 */
class ResettablePair<C : StreamCode, S>(
    val left: S,
    val right: S,
    val code: (Long) -> C,
) where S : BidiStream, S : ResettableSendStream<C>

/** As [ResettablePair], for a carrier whose receive half can stop. */
class StoppablePair<C : StreamCode, S>(
    val left: S,
    val right: S,
    val code: (Long) -> C,
) where S : BidiStream, S : StoppableReceiveStream<C>

/**
 * Two ends of one connection before its handshake completes: a stream [local] opens is handed over at [remote] after
 * [completeHandshake]. [endConnection] is [local] closing the
 * connection: from then on [local]'s opens fail with an [End.WeClosed], and what [remote] sees (its accept loop's end, an
 * early stream's `confirmed()`, its opens) is an [End.PeerClosed] once the handshake completed. [remote] learns of it after the
 * datagram that carries it: a contract awaits that event and never a time. [endSeenBeforeHandshake] is the typed class of the
 * end [remote] sees when [endConnection] came BEFORE the handshake completed: a carrier whose peer closes it cleanly then
 * says [End.PeerClosed], and QUIC, whose server never finished a handshake it was holding, says [End.Lost].
 */
class BidiConnection<S : BidiStream>(
    val local: BidiStreams<S>,
    val remote: BidiStreams<S>,
    val completeHandshake: () -> Unit,
    val endConnection: () -> Unit,
    val endSeenBeforeHandshake: KClass<out End> = End.PeerClosed::class,
)

/** As [BidiConnection], for the unidirectional openers. */
class UniConnection<Out : SendStream, In : ReceiveStream>(
    val local: UniStreams<Out, In>,
    val remote: UniStreams<Out, In>,
    val completeHandshake: () -> Unit,
    val endConnection: () -> Unit,
)

/**
 * A [BidiConnection] whose remote end was bound to accept 0-RTT: [acceptEachEarly] is that end's call of the name, which hands a stream that
 * [connection]'s local end opens while the handshake is incomplete over as [Arrival.Early].
 */
class EarlyBidiConnection<S : BidiStream>(
    val connection: BidiConnection<S>,
    val acceptEachEarly: suspend (suspend (Arrival<S>) -> Unit) -> End,
)

/** As [EarlyBidiConnection], for the unidirectional openers. */
class EarlyUniConnection<Out : SendStream, In : ReceiveStream>(
    val connection: UniConnection<Out, In>,
    val acceptUniEachEarly: suspend (suspend (Arrival<In>) -> Unit) -> End,
)

/**
 * An accept loop whose every arrival is handled INSIDE the loop's `each` block: a stream lives as long as that block, so
 * nothing here stashes a stream to read it later. [results] holds what each handler answered, in the order the handlers
 * finished; [ended] is the [End] the loop came to.
 */
internal class Accepting<R>(
    val results: Channel<R>,
    val ended: Deferred<End>,
)

internal fun <T, R> CoroutineScope.acceptingEach(
    accept: suspend (suspend (T) -> Unit) -> End,
    handle: suspend (T) -> R,
): Accepting<R> {
    val results = Channel<R>(Channel.UNLIMITED)

    @Suppress("LAUNCH_WITHOUT_END") // Who receives from it runs in this scope and ends with it.
    val ended = async { accept { results.send(handle(it)) }.also { results.close() } }
    return Accepting(results, ended)
}

/** The failure a verb answered; fails the test when it succeeded. */
internal fun Outcome<*, *>.failureOrFail(): Failure = fold({ throw AssertionError("expected a failure, the verb succeeded") }, { it })

/** Fails the test with the failure a verb answered. */
internal fun Outcome<*, *>.mustSucceed() {
    fold({ }, { throw AssertionError("expected the verb to succeed, it failed with $it") })
}
