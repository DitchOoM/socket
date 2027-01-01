@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.h2.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Authority
import com.ditchoom.http.ExtendedConnectNotEnabled
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Scheme
import com.ditchoom.http.client.HttpBusy
import com.ditchoom.http.h2.ExtendedConnect
import com.ditchoom.io.Deadline
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.testkit.ownerOnTheTest
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Extended CONNECT tunnels (RFC 8441) on the same [Http2Connection] as requests, against a scripted server on a virtual link: one test
 * per rule, in a forced order and on virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Http2TunnelTest {
    private class Rig(
        val net: VirtualTransport,
        val owner: ConnectionScope,
        val peer: Http2Peer,
        val connection: Http2Connection,
    )

    private val example = Origin.Https("example.test")
    private val chat = ExtendedConnect(ProtocolName.WebSocket, Scheme.Https, Authority("example.test"), RequestTarget("/chat"))

    private fun <T> Outcome<T, Failure>.value(): T = fold({ it }, { fail("expected Ok, was $it") })

    private fun <T> Outcome<T, Failure>.failure(): Failure = fold({ fail("expected a failure, was $it") }, { it })

    // [hello]: the server's SETTINGS, sent at once, or left to the test (a tunnel asked for before they were read).
    private suspend fun TestScope.connected(
        options: Http2Options = Http2Options.Default,
        vararg hello: Pair<Int, Long>,
        helloAtOnce: Boolean = true,
    ): Rig {
        val net = VirtualTransport(VirtualClock(), LinkInfo.ByteStream, HOLD_BOUND, BufferFactory.managed())
        val owner = ownerOnTheTest()
        val connecting = async { owner.connectHttp2(net, example, options.withDispatcher(Dispatchers.Unconfined)) }
        runCurrent()
        val link: MachineHarness = net.open()
        val peer = Http2Peer(link)
        if (helloAtOnce) peer.hello(*hello)
        return Rig(net, owner, peer, connecting.await().value())
    }

    private fun get(path: String): RequestHead =
        RequestHead(Method.Get, RequestTarget(path), HttpVersion.Http2, FieldList(BufferFactory.managed()))

    private val enabled = Http2Peer.SETTINGS_ENABLE_CONNECT_PROTOCOL to 1L

    // The red test of the step: before it a tunnel had a connection of its own, so a request and a tunnel never shared one.
    @Test
    fun aRequestAndATunnelShareOneConnectionAndBothComplete() =
        runTest {
            val rig = connected(hello = arrayOf(enabled))
            val call = rig.connection.send(get("/status")).value()
            val tunnel = rig.connection.tunnel(chat).value()
            assertEquals(1, call.stream.id)
            assertEquals(3, tunnel.stream.id, "the tunnel is the next stream of the same connection")
            val heads = rig.peer.frames().filter { it.type == Http2Peer.HEADERS }
            assertTrue(heads[0].endStream, "the request has no content")
            assertFalse(heads[1].endStream, "RFC 8441 section 4: the tunnel's stream is open in both directions")

            rig.peer.head(3, 200)
            rig.peer.head(1, 200, end = true)
            val response = call.response().value()
            assertEquals(200, response.head.status.code)
            val opened = tunnel.response().value()
            assertEquals(200, opened.head.status.code)

            tunnel.body.write { writeText("ping") }.value()
            assertEquals(
                "ping",
                rig.peer
                    .frames()
                    .single { it.type == Http2Peer.DATA }
                    .text(),
            )
            rig.peer.data(3, "pong", end = true)
            val text = StringBuilder()
            assertIs<End.PeerFinished>(opened.body.readEach { text.append(readString()) })
            assertEquals("pong", text.toString())
            tunnel.body.closeWrite().value()

            response.close()
            opened.close()
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun aServerThatDidNotEnableTheMethodRefusesAndNothingIsSent() =
        runTest {
            val rig = connected(hello = arrayOf(Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 10L))
            assertSame(ExtendedConnectNotEnabled, rig.connection.tunnel(chat).failure())
            assertTrue(rig.peer.frames().none { it.type == Http2Peer.HEADERS }, "RFC 8441 section 3: no HEADERS may be sent")
            // A request on the same connection is not affected.
            assertEquals(
                1,
                rig.connection
                    .send(get("/"))
                    .value()
                    .stream.id,
            )
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun aTunnelAskedForBeforeTheSettingsWaitsAndTheRequestBehindItIsNotHeldUp() =
        runTest {
            val rig = connected(helloAtOnce = false)
            val asking = async { rig.connection.tunnel(chat) }
            runCurrent()
            val request = rig.connection.send(get("/early")).value()
            assertEquals(1, request.stream.id, "the request behind the waiting tunnel got the first stream")
            assertFalse(asking.isCompleted, "no SETTINGS were read: the tunnel waits")
            assertEquals(1, rig.peer.frames().count { it.type == Http2Peer.HEADERS })
            rig.peer.hello(enabled)
            runCurrent()
            assertEquals(
                3,
                asking
                    .await()
                    .value()
                    .stream.id,
            )
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun aTunnelWaitsForAFreeStreamThenIsBusyAtTheDeadline() =
        runTest {
            val rig =
                connected(
                    Http2Options.Default.withSlotWait(Deadline.Within(5.seconds)),
                    enabled,
                    Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 1L,
                )
            val first = rig.connection.send(get("/a")).value()
            val second = async { rig.connection.tunnel(chat) }
            runCurrent()
            rig.net.clock.advance(4.seconds.inWholeNanoseconds)
            runCurrent()
            assertFalse(second.isCompleted, "the peer allows one stream: the tunnel waits")
            rig.net.clock.advance(1.seconds.inWholeNanoseconds)
            runCurrent()
            assertEquals(HttpBusy.Streams, assertIs<RequestNotSent.AllBusy>(second.await().failure()).what)
            first.reset(
                com.ditchoom.http.h2
                    .H2StreamCode(com.ditchoom.http.h2.H2Code.Cancel),
            )
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun aFinalStatusThatIsNotA2xxIsTheServersRefusalAndLettingGoOfItResetsOurOpenHalf() =
        runTest {
            val rig = connected(hello = arrayOf(enabled))
            val tunnel = rig.connection.tunnel(chat).value()
            rig.peer.head(1, 403, end = true)
            val answer = tunnel.response().value()
            assertEquals(403, answer.head.status.code)
            answer.close()
            // The server ended its half; ours was still open, so letting go of the stream resets it with CANCEL (RFC 9113 section 8.1).
            assertEquals(
                Http2Peer.CANCEL.toLong(),
                rig.peer
                    .frames()
                    .single { it.type == Http2Peer.RST_STREAM }
                    .code,
            )
            assertEquals(
                3,
                rig.connection
                    .send(get("/next"))
                    .value()
                    .stream.id,
            )
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun aPeerThatNeverEndsItsDirectionIsResetWithCancelWhenTheGoodbyeBoundPasses() =
        runTest {
            val rig = connected(hello = arrayOf(enabled))
            val tunnel = rig.connection.tunnel(chat).value()
            rig.peer.head(1, 200)
            val opened = tunnel.response().value()
            val reading = async { opened.body.readEach { } }
            tunnel.body.closeWrite().value()
            val saying = async { tunnel.goodbye(5.seconds) }
            runCurrent()
            rig.peer.frames()
            rig.net.advance((5.seconds - 1.milliseconds).inWholeNanoseconds)
            runCurrent()
            assertTrue(rig.peer.frames().none { it.type == Http2Peer.RST_STREAM }, "reset before the bound")
            assertFalse(reading.isCompleted)
            rig.net.advance(2.milliseconds.inWholeNanoseconds)
            runCurrent()
            assertEquals(Goodbye.Unanswered, saying.await())
            assertEquals(
                Http2Peer.CANCEL.toLong(),
                rig.peer
                    .frames()
                    .single { it.type == Http2Peer.RST_STREAM }
                    .code,
            )
            assertEquals(LossKind.EndUnconfirmed, assertIs<End.Lost>(reading.await()).why)
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun aPeerThatEndsItsDirectionWithinTheBoundIsNotReset() =
        runTest {
            val rig = connected(hello = arrayOf(enabled))
            val tunnel = rig.connection.tunnel(chat).value()
            rig.peer.head(1, 200)
            val opened = tunnel.response().value()
            val reading = async { opened.body.readEach { } }
            tunnel.body.closeWrite().value()
            val saying = async { tunnel.goodbye(5.seconds) }
            runCurrent()
            advanceTimeBy(1.seconds)
            rig.peer.data(1, "", end = true)
            runCurrent()
            assertEquals(Goodbye.PeerEnded, saying.await())
            assertTrue(reading.await() === End.PeerFinished)
            assertTrue(rig.peer.frames().none { it.type == Http2Peer.RST_STREAM })
            endAsTheServerDoes(rig.owner, rig.peer)
        }
}

private const val HOLD_BOUND = 8 * 1024 * 1024
