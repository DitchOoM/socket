@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(ExperimentalCoroutinesApi::class, com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.RecordsRealBytes::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.http.Method
import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.Handed
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.testkit.conformance.HeldMemory
import com.ditchoom.sansio.testkit.conformance.assertBoundIsHeld
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Ten thousand echoes of ten bytes on one connection, recorded: at no moment does the client hold more of its factory than it does without a
 * recording and the recording's budget. The clock is the test's and the server is scripted.
 */
class RecordingHoldsItsBoundTest {
    private interface Recorded {
        fun on(settings: HttpSettings): HttpSettings

        fun release()

        object Not : Recorded {
            override fun on(settings: HttpSettings) = settings

            override fun release() = Unit
        }

        class By(
            private val budget: ByteCount,
        ) : Recorded {
            private val recorder: Recorder<FromStart> = Recorder(budget, WhenFull.Stop)

            override fun on(settings: HttpSettings) = settings.withReplay(recorder)

            override fun release() {
                assertIs<Handed.CutAt>(recorder.recording().handed, "ten thousand echoes fit the budget")
                assertTrue(recorder.used <= budget, "counts ${recorder.used}")
                recorder.release()
            }
        }
    }

    /**
     * The echoes of [talk] on a client whose memory is a pool's of its own, which keeps nothing it got back. Its cells are of the size a
     * recording shares among small pieces: for a piece far smaller than a pool's cell the recording goes to the I/O pool, which [held] never sees.
     */
    private suspend fun TestScope.echoes(
        held: HeldMemory,
        recorded: Recorded,
        echoes: Int,
        talk: suspend TestScope.(ClientRig, Int) -> Unit,
    ) {
        val rig =
            ClientRig(
                memory = BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 0, defaultBufferSize = 4.KiB, factory = held),
                settings = recorded::on,
            )
        talk(rig, echoes)
        val _ = rig.cut()
        runCurrent()
        recorded.release()
    }

    private suspend fun TestScope.echo(
        rig: ClientRig,
        url: String,
        answer: () -> Unit,
    ) {
        val call =
            async { rig.http.send(HttpRequest.of(Method.Post, url).withContent(HttpContent.of(Bodies.PlainText, BODY)), Bodies.Text) }
        runCurrent()
        answer()
        runCurrent()
        assertEquals(BODY, call.await().success())
    }

    private suspend fun TestScope.http1(
        rig: ClientRig,
        echoes: Int,
    ) {
        val net = rig.net(PLAIN)
        lateinit var link: com.ditchoom.sansio.testkit.MachineHarness
        repeat(echoes) {
            echo(rig, "http://plain.test/echo") {
                if (it == 0) link = net.open().also { runCurrent() }
                val _ = link.writtenBytes()
                link.feed("HTTP/1.1 200 OK\r\ncontent-length: ${BODY.length}\r\n\r\n$BODY")
            }
        }
    }

    private suspend fun TestScope.http2(
        rig: ClientRig,
        echoes: Int,
    ) {
        lateinit var peer: Http2Peer
        repeat(echoes) {
            echo(rig, "https://a.test/echo") {
                if (it == 0) peer = peer(rig, A)
                val stream = peer.frames().last { frame -> frame.type == Http2Peer.HEADERS }.stream
                peer.head(stream)
                peer.data(stream, BODY, end = true)
            }
        }
    }

    private fun holds(
        name: String,
        talk: suspend TestScope.(ClientRig, Int) -> Unit,
    ) = runTest {
        val without = HeldMemory()
        echoes(without, Recorded.Not, FEW, talk)
        val held = HeldMemory()
        // The budget counts 64 B of heap for each fact as well: of the 1.4 KiB an echo takes of it over HTTP/2, 135 B are memory, 100 KiB in all.
        val least = (without.peak.inWholeBytes + 64.KiB.inWholeBytes).bytes
        assertBoundIsHeld(
            name,
            held,
            bound = BUDGET,
            beside = without.peak,
            least = least,
        ) { echoes(held, Recorded.By(BUDGET), MANY, talk) }
        assertEquals(without.now, held.now, "what is left once the client and the recording are over")
    }

    @Test
    fun ofEchoesOverHttp1() = holds("HTTP/1.1") { rig, echoes -> http1(rig, echoes) }

    @Test
    fun ofEchoesOverHttp2() = holds("HTTP/2") { rig, echoes -> http2(rig, echoes) }

    private companion object {
        const val BODY = "ten bytes."
        const val MANY = 10_000
        const val FEW = 100
        val BUDGET = 1.MiB
    }
}
