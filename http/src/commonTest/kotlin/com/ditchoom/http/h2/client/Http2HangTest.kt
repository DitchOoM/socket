@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.h2.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.H2StreamCode
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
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
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Every way an HTTP/2 client stream can end while its caller writes the request: the write always answers (a piece lent is given back),
 * on virtual time, in a forced order. A stream whose peer answered whole and then reset it is the one the first review found hanging.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Http2HangTest {
    private class Rig(
        val owner: ConnectionScope,
        val link: MachineHarness,
        val peer: Http2Peer,
        val connection: Http2Connection,
    )

    private val example = Origin.Https("example.test")

    private fun <T> Outcome<T>.failure(): Failure = fold({ fail("expected a failure, was Ok") }, { it })

    private suspend fun TestScope.connected(vararg hello: Pair<Int, Long>): Rig {
        val net = VirtualTransport(VirtualClock(), LinkInfo.ByteStream, 1 shl 20, BufferFactory.managed())
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default)
        val connecting = async { owner.connectHttp2(net, example, Http2Options.Default.withDispatcher(Dispatchers.Unconfined)) }
        runCurrent()
        val link = net.open()
        val peer = Http2Peer(link)
        peer.hello(*hello)
        val connection = connecting.await().fold({ it }, { fail("connect failed: $it") })
        return Rig(owner, link, peer, connection)
    }

    private fun post(path: String = "/upload"): RequestHead =
        RequestHead(Method.Post, RequestTarget(path), HttpVersion.Http2, FieldList(BufferFactory.managed()))

    @Test
    fun aResetWithNoErrorAfterAWholeResponseEndsTheUploadWithTheResetNotAHang() =
        runTest {
            val rig = connected()
            val exchange = rig.connection.open(post()).fold({ it }, { fail("open failed: $it") })
            rig.peer.frames()
            rig.peer.head(1, 200)
            rig.peer.data(1, "done", end = true)
            // Our own server answers in full, then stops the upload with RST_STREAM(NO_ERROR) (RFC 9113 section 8.1).
            rig.peer.rst(1, 0)
            runCurrent()
            val writing = async { exchange.body.write { writeText("late") } }
            runCurrent()
            assertTrue(writing.isCompleted, "the write answers: the stream left the table, so the piece lent for it was given back")
            val end = assertIs<End.PeerReset>(writing.await().failure())
            assertEquals(H2Code.NoError, end.code)
            assertEquals(0L, testScheduler.currentTime)
            exchange.reset(H2StreamCode(H2Code.Cancel))
        }
}
