@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.h2.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.FieldList
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RedirectChain
import com.ditchoom.http.RedirectContent
import com.ditchoom.http.RedirectFollower
import com.ditchoom.http.RedirectHop
import com.ditchoom.http.RedirectReply
import com.ditchoom.http.RedirectRequest
import com.ditchoom.http.Url
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** The redirect follower over the real HTTP/2 client connection, on a scripted server: the streams a chain really opens and ends. */
@OptIn(ExperimentalCoroutinesApi::class)
class Http2RedirectTest {
    private val origin = Origin.Https("example.test")

    private class Rig(
        val owner: ConnectionScope,
        val link: MachineHarness,
        val peer: Http2Peer,
        val follower: RedirectFollower,
    )

    private suspend fun TestScope.connected(): Rig {
        val memory = BufferFactory.managed()
        val net = VirtualTransport(VirtualClock(), LinkInfo.ByteStream, 64 * 1024 * 1024, memory)
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default)
        val connecting = async { owner.connectHttp2(net, origin, Http2Options.Default.withDispatcher(Dispatchers.Unconfined)) }
        runCurrent()
        val link = net.open()
        val peer = Http2Peer(link)
        peer.hello()
        val connection = connecting.await().fold({ it }, { fail("connect: $it") })
        val hop: RedirectHop = Http2RedirectHop(connection)
        val follower = RedirectFollower({ Outcome.ok(hop) }, memory, NoClock)
        return Rig(owner, link, peer, follower)
    }

    private fun fieldsOf(vararg pairs: Pair<String, String>): FieldList {
        val list = FieldList(BufferFactory.managed())
        for ((n, v) in pairs) list.add(FieldName(n), v)
        return list
    }

    private fun content(text: String) =
        RedirectContent.Again(
            BufferFactory.managed().allocate(text.length.bytes).also {
                for (c in text) it.writeByte(c.code.toByte())
                it.resetForRead()
            },
        )

    @Test
    fun aRedirectAnswerIsReadToItsEndThenTheNextRequestOpensTheNextStream() =
        runTest {
            val rig = connected()
            val call =
                async {
                    rig.follower.send(
                        RedirectRequest(Method.Get, Url("https://example.test/a"), fieldsOf("accept" to "*/*"), RedirectContent.None),
                    )
                }
            runCurrent()
            rig.peer.head(1, 301, "location" to "/b")
            rig.peer.data(1, "moved", end = true)
            runCurrent()
            val second = rig.peer.frames().filter { it.type == Http2Peer.HEADERS }
            assertEquals(listOf(1, 3), second.map { it.stream })
            rig.peer.head(3, 200, end = true)
            runCurrent()
            val reply: RedirectReply = call.await().fold({ it }, { fail("$it") })
            assertEquals(200, reply.head.status.code)
            assertEquals(1, (reply.chain as RedirectChain.Followed).hops.size)
            assertTrue(rig.peer.frames().none { it.type == Http2Peer.RST_STREAM }, "the redirect's stream was read to its end, not reset")
            reply.close()
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun aTemporaryRedirectSendsTheContentAgainOnTheNextStream() =
        runTest {
            val rig = connected()
            val call =
                async {
                    rig.follower.send(
                        RedirectRequest(
                            Method.Post,
                            Url("https://example.test/a"),
                            fieldsOf(
                                "content-length" to "7",
                            ),
                            content("payload"),
                        ),
                    )
                }
            runCurrent()
            rig.peer.head(1, 307, "location" to "/b", end = true)
            runCurrent()
            rig.peer.head(3, 200, end = true)
            runCurrent()
            val frames = rig.peer.frames()
            val data = frames.filter { it.type == Http2Peer.DATA && it.payload.isNotEmpty() }
            assertEquals(listOf(1, 3), data.map { it.stream }, "the content went on each stream")
            assertEquals(listOf("payload", "payload"), data.map { it.text() })
            call.await().fold({ it }, { fail("$it") }).close()
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun aRedirectBodyOverTheBoundResetsItsStreamAndTheChainGoesOn() =
        runTest {
            val rig = connected()
            val call =
                async { rig.follower.send(RedirectRequest(Method.Get, Url("https://example.test/a"), fieldsOf(), RedirectContent.None)) }
            runCurrent()
            rig.peer.head(1, 302, "location" to "/b")
            rig.peer.data(1, 16_000)
            rig.peer.data(1, 16_000)
            runCurrent()
            val frames = rig.peer.frames()
            assertTrue(frames.any { it.type == Http2Peer.RST_STREAM && it.stream == 1 }, "the stream was reset instead of read on")
            rig.peer.head(3, 200, end = true)
            runCurrent()
            call.await().fold({ it }, { fail("$it") }).close()
            endAsTheServerDoes(rig.owner, rig.peer)
        }
}

private object NoClock : com.ditchoom.sansio.Clock {
    override fun now() = com.ditchoom.sansio.Nanos(0)

    override suspend fun sleepUntil(time: com.ditchoom.sansio.Nanos) {}
}
