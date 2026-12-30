@file:OptIn(ExperimentalSansIoApi::class, com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.http.client.orders

import com.ditchoom.http.client.ClientRig
import com.ditchoom.io.testkit.CancelledBy
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.testkit.orders.Effort
import com.ditchoom.sansio.testkit.orders.World
import com.ditchoom.sansio.testkit.orders.everyOrder
import kotlin.test.Test

/**
 * An HTTP client's calls against a server that may answer, finish, reset or vanish at any moment, a caller that may leave, and timers that may
 * go off before what is on its way: every call is answered once, nothing is kept, and no end names a side that ended nothing. The orders run
 * here are those in which the fewest events had to wait; the JVM runs more of them (`ClientOrdersWideTest`), `:http:ordersDeepTest` most.
 */
internal object ClientWorlds {
    /** Two callers one after the other on HTTP/1.1; the second may leave. */
    val http1: World.() -> Unit = {
        val client = ClientInAWorld(this)
        client.serves(ClientRig.PLAIN) { n, link ->
            client.http1(n, link, listOf("one", "two"))
            client.leaves(n, link)
        }
        val first = client.get("the first GET", ClientRig.PLAIN)
        client.get("the second GET", ClientRig.PLAIN, CancelledBy.TheEvent("the second caller leaves")) { first.isAnswered }.let { }
    }

    /** Two callers at once on one HTTP/2 connection; the first may leave. */
    val http2: World.() -> Unit = {
        val client = ClientInAWorld(this)
        client.serves(ClientRig.A) { n, link ->
            client.http2(n, link, "content")
            client.leaves(n, link)
        }
        client.get("the first GET", ClientRig.A, CancelledBy.TheEvent("the first caller leaves")).let { }
        client.get("the second GET", ClientRig.A).let { }
    }

    /** Nobody but the client's silence limit ends this connection: not while what the server sent lies unread, since then its reader is late. */
    val silence: World.() -> Unit = {
        val client = ClientInAWorld(this)
        val pieces = listOf("one", "two")
        var fed = 0
        client.serves(ClientRig.PLAIN, most = 1) { n, link -> client.http1(n, link, pieces, fed = { fed++ }) }
        val name = "the GET"
        client.get(name, ClientRig.PLAIN).let { }
        always("no call is silent while a piece waits for its reader") {
            // Once the answer is whole its connection is the pool's again, which may end it before the last piece was read.
            !client.hasLost || fed == pieces.size || (client.given[name] ?: 0) >= fed
        }
    }

    /** One caller after the other, asking what the pool still believes of a connection that has ended. */
    val view: World.() -> Unit = {
        val client = ClientInAWorld(this)
        client.serves(ClientRig.PLAIN) { n, link ->
            client.http1(n, link, listOf("one"))
            client.leaves(n, link)
        }
        client.askOneView(ClientRig.PLAIN)
        val first = client.get("the first GET", ClientRig.PLAIN)
        client.get("the second GET", ClientRig.PLAIN) { first.isAnswered }.let { }
    }
}

/**
 * The first few hundred orders of each world, on every platform. The same test runs the same orders everywhere, and the client in these worlds is
 * common code on the world's turns, so what another platform adds is its compiler, not another order. An order costs 1 to 2 ms on Node, and
 * more than ten times that beside other work: thousands of them took longer than a test there may.
 */
class ClientOrdersTest {
    private val quick = Effort.Default.withRuns(300).withSamples(50)

    @Test
    fun http1CallsEndOnceInEveryOrder() = everyOrder(quick, ClientWorlds.http1).let { }

    @Test
    fun http2CallsEndOnceInEveryOrder() = everyOrder(quick, ClientWorlds.http2).let { }

    @Test
    fun whoStillBelievesInAConnectionThatHasEnded() = everyOrder(quick, ClientWorlds.view).disagreements.forEach { println(it) }

    @Test
    fun aCallIsNotSilentWhileAPieceWaitsForItsReader() = everyOrder(quick, ClientWorlds.silence).let { }
}
