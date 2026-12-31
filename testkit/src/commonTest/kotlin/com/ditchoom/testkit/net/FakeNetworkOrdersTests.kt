@file:OptIn(ExperimentalSansIoApi::class, ExperimentalIoApi::class)

package com.ditchoom.testkit.net

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.writeText
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.CancelledBy
import com.ditchoom.io.testkit.calls
import com.ditchoom.io.testkit.turns
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.testkit.orders.Effort
import com.ditchoom.sansio.testkit.orders.Ends
import com.ditchoom.sansio.testkit.orders.World
import com.ditchoom.sansio.testkit.orders.everyOrder
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import kotlinx.coroutines.launch
import kotlin.test.Test

/** An app's client and server over plain TCP on the [FakeNetwork] of a world: its crossings and the turns of both are events in every order. */
class FakeNetworkOrdersTests {
    /** The client says hello and finishes; the server answers what it heard and closes. The client may leave, and the network may go. */
    private val world: World.() -> Unit = {
        val turns = turns()
        val net = FakeNetwork(this, turns)
        var offline = false
        net.host("server") {
            launch {
                net
                    .bindTcp(
                        BindTo.anyAddress(Port(80)),
                        ServerTls.Plaintext,
                    ) { serve { readEach { write(this).let { } }.let { } } }
                    .let { }
            }
        }
        var heard = ""
        var whole = false
        val call =
            calls("the call", turns, cancelledBy = CancelledBy.TheEvent("the caller leaves")) {
                net
                    .connectTcp(Dial("server", 80), ClientTls.Plaintext) {
                        write { writeText("hello") }.fold(
                            {
                                closeWrite().let { }
                                when (val end = readEach { heard += readString() }) {
                                    is End.PeerFinished -> Outcome.ok(heard.also { whole = true })
                                    else -> Outcome.failed(end)
                                }
                            },
                            { Outcome.failed(it) },
                        )
                    }.fold({ it }, { Outcome.failed(it) })
            }
        may("the network goes", ends = Ends.Nothing) {
            offline = true
            net.offline()
        }
        always("what came is a beginning of what was sent") { "hello".startsWith(heard) }
        always("an answer that ended in order is whole") { !whole || offline || heard == "hello" }
        inTheEnd("no connection is left") { !call.isAnswered || net.liveLinks == 0 }
    }

    @Test
    fun aClientAndAServerInManyOrders() = everyOrder(Effort.Default.withRuns(400).withSamples(100), world).let { }
}
