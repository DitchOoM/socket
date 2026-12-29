@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.within
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.tcp.nwhelpers.SocketErrorTypeDns
import com.ditchoom.tcp.nwhelpers.SocketErrorTypePosix
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CompletableDeferred
import platform.posix.EHOSTUNREACH
import platform.posix.ENETDOWN
import platform.posix.ENETUNREACH
import kotlin.concurrent.AtomicReference
import kotlin.time.Duration

/** The state of a listener as Network.framework numbers it (`nw_listener_state_t`). */
internal enum class NwListenerState {
    Invalid,

    /** It cannot listen as things are, and says why ([NwSaid.wait]). */
    Waiting,
    Ready,
    Failed,
    Cancelled,
    ;

    companion object {
        /** A number of a later system's is [Invalid]: it says nothing this code knows. */
        fun of(code: Int): NwListenerState = entries.getOrElse(code) { Invalid }
    }
}

/**
 * What came with a state: an error of [domain] and [code], as the shim numbers them (both 0 for none), in [words]. The headers say of
 * `waiting` only that the listener waits for a usable network; the error is all that tells one wait from another.
 */
internal class NwSaid(
    val domain: Int,
    val code: Int,
    val words: String,
) {
    /** What waiting for this comes to. */
    enum class Wait {
        /** It may end by itself. */
        MayPass,

        /** It will not. */
        ForGood,
    }

    /**
     * Whether a wait for this may end by itself. It may when what is missing is the network: it is down, or there is no route yet, or no
     * word on why, or a word of the name service. All else is refused at once, as `bind` refuses it on every platform: the address, the port or the
     * right to it, no descriptor or memory left, a TLS setup, and what this code does not know.
     */
    val wait: Wait
        get() =
            when (domain) {
                NO_ERROR, SocketErrorTypeDns -> Wait.MayPass
                SocketErrorTypePosix -> if (code in NO_NETWORK_YET) Wait.MayPass else Wait.ForGood
                else -> Wait.ForGood
            }

    companion object {
        private const val NO_ERROR = 0
        private val NO_NETWORK_YET = setOf(ENETDOWN, ENETUNREACH, EHOSTUNREACH)

        val Nothing = NwSaid(NO_ERROR, 0, "no error")
    }
}

/** What a listener's state means to the one who starts it. */
internal enum class ListenerSays {
    Nothing,

    /** The start is over: it listens. */
    Started,

    /** The start is over: it does not listen, for the reason that came with the state. */
    Refused,

    /** A listener that listened does no more. */
    Ended,
}

/**
 * The states of one listener, in the order Network.framework tells them, on any thread: the first that says whether it listens ends the
 * start, once. A `waiting` does when its reason cannot pass; else the start goes on until [atTheLimit], since Network.framework itself may
 * wait for ever. Once it listened, a wait is Network.framework's to end.
 */
internal class ListenerStates {
    private val phase = ListenerPhase()

    fun on(
        state: NwListenerState,
        said: NwSaid,
    ): ListenerSays =
        when (state) {
            NwListenerState.Invalid -> ListenerSays.Nothing
            NwListenerState.Waiting ->
                when (said.wait) {
                    NwSaid.Wait.MayPass -> ListenerSays.Nothing
                    NwSaid.Wait.ForGood -> if (phase.refused()) ListenerSays.Refused else ListenerSays.Nothing
                }
            NwListenerState.Ready -> if (phase.listens()) ListenerSays.Started else ListenerSays.Nothing
            NwListenerState.Failed, NwListenerState.Cancelled ->
                when (phase.ends()) {
                    ListenerPhase.Ending.Refusal -> ListenerSays.Refused
                    ListenerPhase.Ending.News -> ListenerSays.Ended
                    // Cancelled because it was refused, which was told, or [startWasTold] says it.
                    ListenerPhase.Ending.Known -> ListenerSays.Nothing
                }
        }

    /** The time for the start is up: [ListenerSays.Refused] when that ends it, [ListenerSays.Nothing] when a state had ended it. */
    fun atTheLimit(): ListenerSays = if (phase.refused()) ListenerSays.Refused else ListenerSays.Nothing

    /** [ListenerSays.Started] was told: [ListenerSays.Ended] when it ended while that was told, which is the caller's to tell. */
    fun startWasTold(): ListenerSays = if (phase.endedInTelling()) ListenerSays.Ended else ListenerSays.Nothing
}

/** How the start of a listener ended. */
internal sealed interface ListenerStarted {
    data object Listening : ListenerStarted

    /** It does not listen, for [why]: what came with the state that said so or, when the limit ended the start, with the last wait. */
    class Refused(
        val why: NwSaid,
    ) : ListenerStarted
}

/**
 * One start of a listener. A listener that waits for what may pass has [limit] on [clock] from its first wait on (none when the caller chose
 * an infinite one: then only a state or a cancel ends it); one that says at once
 * whether it listens arms no timer. [told] hears [ListenerSays.Started] and [ListenerSays.Ended], in that order, on the thread of the state.
 */
internal class ListenerStart(
    private val clock: Clock,
    private val limit: Duration,
    private val told: (ListenerSays) -> Unit,
) {
    private val states = ListenerStates()
    private val waitsFor = AtomicReference(NwSaid.Nothing)
    private val spoke = CompletableDeferred<Unit>()
    private val over = CompletableDeferred<ListenerStarted>()

    /** Any thread: Network.framework says [state], with [said]. */
    fun on(
        state: NwListenerState,
        said: NwSaid,
    ) {
        if (state == NwListenerState.Waiting) waitsFor.value = said
        when (val says = states.on(state, said)) {
            ListenerSays.Nothing -> if (state == NwListenerState.Waiting) spoke.complete(Unit).let { }
            ListenerSays.Started -> {
                told(says)
                if (states.startWasTold() == ListenerSays.Ended) told(ListenerSays.Ended)
                end(ListenerStarted.Listening)
            }
            ListenerSays.Refused -> end(ListenerStarted.Refused(said))
            ListenerSays.Ended -> told(says)
        }
    }

    private fun end(how: ListenerStarted) {
        over.complete(how).let { }
        spoke.complete(Unit).let { }
    }

    /** Runs [begin], which starts the listener, and waits until it listens or does not. */
    suspend fun await(begin: () -> Unit): ListenerStarted {
        begin()
        spoke.await()
        if (over.isCompleted) return over.await()
        return clock.within(limit, {
            // A state that ended the start in this moment has its word: it is told right after.
            if (states.atTheLimit() == ListenerSays.Refused) ListenerStarted.Refused(waitsFor.value) else over.await()
        }) { over.await() }
    }
}
