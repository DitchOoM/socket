@file:OptIn(ExperimentalSansIoApi::class, ExperimentalIoApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.client.orders

import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.ClientRig
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.h2.client.Frame
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.http.h2.client.Http2Peer.Companion.HEADERS
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.CancelledBy
import com.ditchoom.io.testkit.calls
import com.ditchoom.io.testkit.turns
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.orders.Awaited
import com.ditchoom.sansio.testkit.orders.Ends
import com.ditchoom.sansio.testkit.orders.World
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * An HTTP client in a [world], its own coroutines and its callers' on the world's turns, its connections scripted links whose server is made
 * of the world's events.
 */
internal class ClientInAWorld(
    private val world: World,
    settings: (HttpSettings) -> HttpSettings = { it },
) {
    val on: CoroutineDispatcher = world.turns()
    val rig = ClientRig(memory = world.memory, clock = world.clock, settings = { settings(it.withDispatcher(on)) })

    /** How many pieces of content each caller was given. */
    val given = HashMap<String, Int>()

    /** Whether a connection has ended. */
    val hasLost: Boolean get() = links.any { it.isEnded }

    init {
        world.lastly { CoroutineScope(on + CoroutineName("the shutdown")).launch { rig.cut().let { } } }
    }

    /** GET of [origin] by the caller [name], who reads the answer piece by piece. */
    fun get(
        name: String,
        origin: Origin,
        cancelledBy: CancelledBy = CancelledBy.Nobody,
        whenever: () -> Boolean = { true },
    ): Awaited =
        world.calls(name, on, whenever, cancelledBy) {
            val result =
                rig.http.send(HttpRequest.of(Method.Get, "$origin/")) {
                    var text = ""
                    body
                        .readEach {
                            text += List(remaining) { readByte().toInt().toChar() }.joinToString("")
                            given[name] = (given[name] ?: 0) + 1
                        }.let { }
                    text
                }
            when (result) {
                is HttpResult.Success -> Outcome.ok(result.value)
                is HttpResult.NoResponse -> Outcome.failed(result.why)
                is HttpResult.Incomplete -> Outcome.failed(result.why)
                else -> Outcome.ok("$result")
            }
        }

    /** Each dial to [origin] comes up, and [serve] adds what its server does, given its number from one. */
    fun serves(
        origin: Origin,
        most: Int = 8,
        serve: (Int, MachineHarness) -> Unit,
    ) {
        for (n in 1..most) {
            world.comes("connection $n comes up", whenever = { rig.net(origin).let { it.waiting > 0 && it.dials == n } }) {
                val link = rig.net(origin).open()
                links += link
                world.link("connection $n", link).let { }
                serve(n, link)
            }
        }
    }

    /** Who says which connections of [origin] can carry the next call, whenever no call has one: the links, and the pool that lends them. */
    fun askOneView(origin: Origin.Http) {
        val net = rig.net(origin)
        // Looked up each time: a site without a connection is given up, and the next call has a new one.
        val pool = {
            rig.http.core.sites
                .at(origin)
                .own
        }
        world.oneFact("how many connections can carry a call", onItsWay = { net.waiting > 0 || pool().lentCount() > 0 }) {
            holder("the links") { links.count { !it.isEnded && !it.hasRefused } }
            holder("the pool") { pool().idleCount() }
        }
    }

    private val links = ArrayList<MachineHarness>()

    /** An HTTP/1.1 server on connection [n]: its answer to each request comes in a head and [pieces]. */
    fun http1(
        n: Int,
        link: MachineHarness,
        pieces: List<String>,
        fed: () -> Unit = {},
    ) {
        var text = ""
        val requests = {
            text += if (link.isEnded) "" else link.written()
            text.split("GET ").size - 1
        }
        var done = 0
        for (k in 1..MOST_REQUESTS) {
            val up = { !link.isEnded && !link.hasRefused }
            var sent = 0
            world.comes("connection $n: head of answer $k", whenever = { up() && requests() >= k && done == k - 1 && sent == 0 }) {
                sent = 1
                link.feed("HTTP/1.1 200 OK\r\ncontent-length: ${pieces.sumOf { it.length }}\r\n\r\n")
            }
            for ((i, piece) in pieces.withIndex()) {
                world.comes("connection $n: piece ${i + 1} of answer $k", whenever = { up() && sent == i + 1 && done == k - 1 }) {
                    sent++
                    if (i == pieces.lastIndex) done = k
                    fed()
                    link.feed(piece)
                }
            }
        }
    }

    /** An HTTP/2 server on connection [n]; it may reset a stream or say goodbye. */
    fun http2(
        n: Int,
        link: MachineHarness,
        piece: String,
    ) {
        val peer = Http2Peer(link)
        val up = { !link.isEnded && !link.hasRefused }
        val frames = ArrayList<Frame>()
        var hello = false
        val asked = asked@{ k: Int ->
            if (up()) frames += peer.written()
            // A server that has not said hello says nothing else.
            if (!hello) return@asked NO_STREAM
            frames
                .filter { it.type == HEADERS }
                .map { it.stream }
                .distinct()
                .getOrNull(k - 1) ?: NO_STREAM
        }
        world.comes("connection $n: the server's hello", whenever = up) {
            hello = true
            peer.hello()
        }
        for (k in 1..MOST_REQUESTS) {
            var heard = false
            var over = false
            world.comes("connection $n: head of answer $k", whenever = { up() && asked(k) != NO_STREAM && !heard && !over }) {
                heard = true
                peer.head(asked(k))
            }
            world.comes("connection $n: content of answer $k", whenever = { up() && heard && !over }) {
                over = true
                peer.data(asked(k), piece, end = true)
            }
            world.may("connection $n: the server resets stream $k", whenever = { up() && asked(k) != NO_STREAM && !over }, ends = PEER) {
                over = true
                peer.rst(asked(k), CANCEL)
            }
        }
        world.may(
            "connection $n: the server says goodbye",
            whenever = { up() && hello },
            ends = PEER,
        ) { peer.goAway(asked(1).coerceAtLeast(0), 0) }
    }

    /** The server or the network may end connection [n] at any time. */
    fun leaves(
        n: Int,
        link: MachineHarness,
    ) {
        world.may("connection $n: the server finishes", whenever = { !link.isEnded }) { link.finish() }
        world.may("connection $n: the server resets", whenever = { !link.isEnded }) { link.end(End.PeerReset(EndCode.None)) }
        world.may("connection $n: the network goes", whenever = { !link.isEnded }) { link.end(End.Lost(LossKind.NetworkGone)) }
    }

    private companion object {
        const val MOST_REQUESTS = 2
        const val NO_STREAM = -1
        const val CANCEL = 8
        val PEER = Ends.OnThePeersSide
    }
}
