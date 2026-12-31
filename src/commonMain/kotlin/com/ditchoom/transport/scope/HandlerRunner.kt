@file:OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class, InternalIoApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Port
import com.ditchoom.io.Begins
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.startOwed
import com.ditchoom.io.takeOnce
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * How a server runs the app's handlers, the same for a TCP connection and an HTTP request: on [workers] ([TransportConfig.workers]), never on
 * the thread that accepts, reads or writes, and with [handled]'s answer to a throw. A server's accept loop is [each].
 */
@InternalSocketApi
class HandlerRunner(
    val workers: CoroutineDispatcher,
) {
    private val numbers = AtomicLong(0L)

    /**
     * Runs [handler] for every connection [accepted] emits, each in its own coroutine on [on] ([workers] for an app's handler; a protocol
     * above that has work of its own there names another place, so that handlers that block never hold its connections up); returns once [accepted] ended and every
     * handler returned. [seat] places a connection before its handler runs, and is told its number: 0 for the first this server accepted, then 1,
     * 2, in the order they were accepted. [handler] gets what its [Seating] holds. A connection is closed by [close] when its handler ends, unless
     * its seat says it has ended already.
     */
    suspend fun <C : Any, A> each(
        accepted: Flow<C>,
        on: CoroutineDispatcher = workers,
        close: suspend (C) -> Unit,
        seat: suspend (C, number: Long) -> Seating<A>,
        handler: suspend C.(A) -> Unit,
    ) = coroutineScope {
        accepted.collect { connection ->
            val number = numbers.fetchAndAdd(1L)
            // Nobody else closes what the accept delivered: the handler's work holds it, and closes it however the handler ends.
            val once = takeOnce(connection) { close(it) }
            startOwed(once, on, begins = Begins.Always, work = {
                when (val place = seat(connection, number)) {
                    is Seating.Held ->
                        handled(threw = {
                            once.take({ }, { }, { })
                            place.threw(it)
                        }) { connection.handler(place.about) }
                    // Closed by whoever ended it: taken only so that [once] does not close it again.
                    Seating.Ended -> once.take({ }, { }, { })
                    Seating.Refused -> Unit
                }
            }) { }
        }
    }

    /** Runs a request's [handler] on [workers], for a caller that is a coroutine already; its throw is raised here as it was thrown, never a copy. */
    suspend fun <R> onWorkers(handler: suspend () -> R): R =
        withContext(workers) {
            handled(threw = { Result.failure(it) }) { Result.success(handler()) }
        }.getOrThrow()
}

/** The place of one accepted connection, as its transport made it. */
@InternalSocketApi
sealed interface Seating<out A> {
    /** An owner has it: its handler runs with [about], and [threw] ends the connection, as its owner's [OnThrow] says, when the handler throws. */
    class Held<out A>(
        val about: A,
        val threw: (Throwable) -> Unit,
    ) : Seating<A>

    /** Its owner had ended, and the connection with it: no handler runs. */
    data object Ended : Seating<Nothing>

    /** It got no owner: no handler runs, and the server closes it. */
    data object Refused : Seating<Nothing>
}

/**
 * [handler]'s value, or what [threw] makes of its throw: a throw out of an app's handler ends the one thing it handled and never the server. A
 * cancellation is no failure of the handler: [cancelled] ends what was handled, and it goes on.
 */
@InternalSocketApi
inline fun <R> handled(
    threw: (Throwable) -> R,
    cancelled: () -> Unit = { },
    handler: () -> R,
): R =
    try {
        handler()
    } catch (e: CancellationException) {
        cancelled()
        throw e
    } catch (e: Throwable) {
        threw(e)
    }

/** Whether anybody served a bound listener, told once as [ServerNeverServed] when it ends and nobody had. */
@InternalSocketApi
class ServedOnce {
    private val settled = AtomicBoolean(false)

    /** Somebody serves it, or takes a connection. */
    fun served() = settled.store(true)

    /** The listener at [at] stopped accepting or ended. */
    fun ended(
        watch: Watch,
        at: Where,
        port: () -> Port,
    ) {
        if (settled.exchange(true)) return
        watch.tell(Scopes, Level.Warning) { ServerNeverServed(at, port().number) }
    }
}
