@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicConnectionLife
import com.ditchoom.quic.QuicError
import com.ditchoom.sansio.testkit.orders.Effort
import com.ditchoom.sansio.testkit.orders.OrdersRun
import com.ditchoom.sansio.testkit.orders.World
import com.ditchoom.sansio.testkit.orders.everyOrder
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Two real quiche connections on a virtual clock, in every order of what the apps, the peer, the path and the system do, a third of a round trip
 * apart. The pair cannot be stepped from outside, so a world writes an order down and it is then played on a pair of its own. Every request
 * comes back or fails, the connection ends once, and no end names a side that ended nothing.
 */
class QuicOrdersTests {
    private enum class Does(
        val words: String,
    ) {
        Asks("a request is sent"),
        AsksAgain("another request is sent"),
        CallerLeaves("the first caller leaves"),
        ClientCloses("the client closes at once"),
        ClientClosesInOrder("the client closes in order"),
        ServerCloses("the server closes at once"),
        PathDies("the path goes dark"),
        PathComesBack("the path comes back"),
        Moves("the client is told to move to another network"),
    }

    /** What the client's parts say of the server's close. */
    private val views = StaleCopies("the client's connection is over")

    private fun play(order: List<Does>): String {
        var fault = ""
        VirtualPair.with(scenarioOptions, oneWay = ONE_WAY) { pair ->
            val accepted = serveEchoes(pair)
            pair.runUntil { accepted.isCompleted }
            val server = accepted.await()
            val connection = pair.client.connection
            val client = connection.public()
            val asked = ArrayList<Job>()

            fun ask() {
                asked +=
                    launch {
                        // swallowed-cause-ok: a request may fail in any way its connection ended; what is asked is that it is over
                        runCatching { pair.requestOnce(REQUEST, readWithin = 10.seconds) }
                    }
            }
            for (does in order) {
                when (does) {
                    Does.Asks, Does.AsksAgain -> ask()
                    Does.CallerLeaves -> asked.first().cancel()
                    Does.ClientCloses -> connection.closeNow(QuicError.NoError)
                    Does.ClientClosesInOrder -> launch { client.close(Shutdown.Graceful(1.seconds)).let { } }.let { }
                    Does.ServerCloses -> server.closeNow(QuicError.NoError)
                    Does.PathDies -> pair.defaultDark = true
                    Does.PathComesBack -> pair.defaultDark = false
                    Does.Moves -> if (client.life() !is QuicConnectionLife.Ended) pair.moveNow()
                }
                // In steps of a millisecond, since a part that hears late has heard by the next event.
                repeat(STEP_MILLIS) {
                    pair.runFor(1.milliseconds)
                    val coreOver = connection.end() is EdgeEnd.Ended
                    views.look(
                        order.joinToString { it.words },
                        "quiche" to (coreOver || pair.clientQuicheDrains()),
                        "the core's connection" to coreOver,
                        "the public connection" to (client.life() is QuicConnectionLife.Ended),
                    )
                }
            }
            pair.runFor(50.seconds)
            val weClosed = order.any { it == Does.ClientCloses || it == Does.ClientClosesInOrder }
            val anyClosed = weClosed || Does.ServerCloses in order
            val life = client.life()
            if (asked.any { !it.isCompleted }) fault = "a request still waits, and the connection is $life"
            if (life is QuicConnectionLife.Ended) {
                val end = life.end
                if (end is QuicConnectionEnd.Closed.ByUs && !weClosed) fault = "the client says that it closed: $end"
                if (end is QuicConnectionEnd.Closed.ByPeer &&
                    Does.ServerCloses !in order
                ) {
                    fault = "the client says that the server closed: $end"
                }
            } else if (anyClosed && Does.PathDies !in order) {
                fault = "a side closed, and the client's connection is $life"
            }
            coroutineContext.cancelChildren()
        }
        return fault
    }

    private val world: World.() -> Unit = {
        val order = ArrayList<Does>()
        comes(Does.Asks.words) { order += Does.Asks }
        for (does in listOf(Does.AsksAgain, Does.ClientCloses, Does.ClientClosesInOrder, Does.ServerCloses, Does.PathDies, Does.Moves)) {
            may(does.words) { order += does }
        }
        may(Does.CallerLeaves.words, whenever = { Does.Asks in order }) { order += Does.CallerLeaves }
        may(Does.PathComesBack.words, whenever = { Does.PathDies in order }) { order += Does.PathComesBack }
        inTheEnd("every request is over and the end is the right side's") { play(order).let { it.isEmpty() || throw AssertionError(it) } }
    }

    internal fun every(effort: Effort): OrdersRun = everyOrder(effort, world).also { println(views) }

    @Test
    fun everyRequestIsOverAndTheEndIsTheRightSides() = every(Effort.Default.withRuns(100).withSamples(50)).let { }

    private companion object {
        val ONE_WAY = 6.milliseconds
        const val REQUEST = 3_000
        const val STEP_MILLIS = 4
    }
}
