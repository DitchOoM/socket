package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.CallerSide
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.core.path.NextRung
import com.ditchoom.quic.quiche.core.path.PathNews
import com.ditchoom.quic.quiche.core.udp.SocketPin
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext

/** A feed's question of where the route to its peer leaves from. It is made as the thing it is asked for is heard, which is its turn. */
internal class RouteQuestion {
    val asked: RouteTurn = RouteTurn.next()
}

/**
 * Where the route to the peer leaves from, as one network feed asks for it: one question for each thing it hears, however many steps that
 * thing takes. The feed's coroutine only.
 */
@CallerSide
internal class FeedRoute(
    private val monitor: NetworkMonitor,
    private val source: suspend (RouteQuestion) -> RouteSource,
) {
    private var last: Answer = Answer.None

    /** The answer to [question]: a new one, or the one it already has. */
    suspend fun asked(question: RouteQuestion): RouteSource {
        when (val known = last) {
            is Answer.Given -> if (known.question === question) return known.source
            is Answer.None -> Unit
        }
        // Before the question: what is said while it is out is not in its answer.
        val heard = monitor.heardSoFar()
        return source(question).also { last = Answer.Given(question, heard, it) }
    }

    /** The last answer while the platform has said nothing since it was asked for, if it names a source; else [question]'s. */
    suspend fun standing(question: RouteQuestion): RouteSource {
        when (val known = last) {
            is Answer.Given -> if (known.stands(monitor.heardSoFar())) return known.source
            is Answer.None -> Unit
        }
        return asked(question)
    }

    private sealed interface Answer {
        data object None : Answer

        /** [source] answered [question], when the platform had said [heard]. */
        class Given(
            val question: RouteQuestion,
            private val heard: Heard,
            val source: RouteSource,
        ) : Answer {
            fun stands(now: Heard): Boolean =
                source !is RouteSource.Unresolved && now.observations == heard.observations && now.reading == heard.reading
        }
    }
}

/**
 * Feeds [target] what concerns a connection whose socket was opened [on]: the networks' news ([feedNetwork]), or its own path's alone where
 * its peer is this host ([feedThisHost]).
 */
internal fun CoroutineScope.feedClient(
    on: OpenedOn,
    monitor: NetworkMonitor,
    target: FeedTarget,
    routeSource: suspend (RouteQuestion) -> RouteSource,
    onMove: OnMove,
    opened: Heard,
    context: CoroutineContext = setupLane,
    timer: FeedTimer,
    bindKey: suspend (String) -> PathKey = ::hostBindKey,
): Job =
    when (on) {
        is OpenedOn.ThisHost -> feedThisHost(target, context)
        is OpenedOn.Known, is OpenedOn.Unknown -> feedNetwork(monitor, target, routeSource, onMove, opened, context, timer, bindKey)
    }

/**
 * The feed of a connection to this host itself. What the platform says of its networks is not about it: it asks for no route, moves for no
 * change, holds no standby link, and is never told that a network went. Its path can still go silent (a system that took the socket of a
 * suspended app back), and each silence it declares asks for a fresh port on the address it has, as it would over a network. A connection that
 * does not move on its own declares none ([silenceOf]).
 */
private fun CoroutineScope.feedThisHost(
    target: FeedTarget,
    context: CoroutineContext,
): Job =
    launch(context + CoroutineName("quic-core/this-host")) {
        // Silences are counted from 1.
        var served = 0L
        while (true) {
            target.news.wake.pending
                .receive()
            val look = target.look()
            if (look.told.news !is PathNews.Silent || look.told.silences == served) continue
            served = look.told.silences
            val on = NetworkId.Unidentified
            target.rebind(sameAddressAnyPort(look.carried.local), priorOf(on), on, SocketPin.Default, NextRung.Same)
        }
    }
