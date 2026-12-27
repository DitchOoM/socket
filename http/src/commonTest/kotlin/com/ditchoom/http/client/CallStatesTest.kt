@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Origin
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.whole.CallStatesSuite
import com.ditchoom.http.client.whole.OneAtATime
import com.ditchoom.http.client.whole.OneStreamAtATime
import com.ditchoom.http.client.whole.StreamStatesSuite
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.sansio.testkit.MachineHarness
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The table of a call's states on HTTP/1.1: one connection, so a second call waits for it. */
class CallStatesHttp11Test : CallStatesSuite() {
    override fun served(
        settings: (HttpSettings) -> HttpSettings,
        script: suspend Told.() -> Unit,
    ) = runTest {
        val rig = ClientRig(settings = { settings(it.withPool(it.pool.withMaxConnections(1))) })
        Told(this, Http11(this, rig)).script()
        rig.cut()
    }

    /** Its silence frees the place of each call in turn: nobody waits for a connection that is dead longer than those before it do. */
    @Test
    fun aDeadConnectionHoldsNobodyInTheLine() =
        served {
            used()
            val running = get(Seen())
            val seen = Seen()
            val waits = get(seen)
            val last = get(Seen())
            server.pass(10.seconds)
            assertIs<HttpResult.NoResponse>(running.await())
            assertSame(CallState.InFlight.Connecting.Dialling, seen.now, "on a connection of its own, not on the dead one")
            server.comesUp()
            answer("ok")
            assertIs<HttpResult.Success<*>>(waits.await())
            answer("ok")
            assertIs<HttpResult.Success<*>>(last.await())
        }

    private class Http11(
        test: TestScope,
        rig: ClientRig,
    ) : Scripted(test, rig, ClientRig.PLAIN) {
        override val version: HttpVersion get() = HttpVersion.Http11
        private lateinit var link: MachineHarness

        override fun up() {
            link = rig.link(origin)
        }

        override fun head(
            status: Int,
            length: Int,
            fields: List<Pair<String, String>>,
        ) = link.feed(
            "HTTP/1.1 $status X\r\n" + (fields + ("content-length" to "$length")).joinToString("") { "${it.first}: ${it.second}\r\n" } +
                "\r\n",
        )

        override fun piece(
            text: String,
            isLast: Boolean,
        ) = if (text.isEmpty()) Unit else link.feed(text)

        override fun dies() = link.lose()
    }
}

/** The same table on HTTP/2: a server that allows one stream. */
class CallStatesHttp2Test : StreamStatesSuite() {
    override fun served(
        settings: (HttpSettings) -> HttpSettings,
        script: suspend Told.() -> Unit,
    ) = runTest {
        val rig = ClientRig(settings = settings)
        Told(this, Http2(this, rig)).script()
        rig.cut()
    }

    private class Http2(
        test: TestScope,
        rig: ClientRig,
    ) : Scripted(test, rig, ClientRig.A),
        OneStreamAtATime {
        override val version: HttpVersion get() = HttpVersion.Http2
        private lateinit var link: MachineHarness
        private lateinit var peer: Http2Peer
        private var stream = 1

        override fun up() {
            link = rig.link(origin)
            peer = Http2Peer(link)
            peer.hello(Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 1)
            stream = 1
        }

        override fun head(
            status: Int,
            length: Int,
            fields: List<Pair<String, String>>,
        ) = peer.head(stream, status, *(fields + ("content-length" to "$length")).toTypedArray())

        override fun piece(
            text: String,
            isLast: Boolean,
        ) {
            peer.data(stream, text, end = isLast)
            if (isLast) stream += 2
        }

        override fun lastPieceAndNoMoreStreams(text: String) {
            peer.hello(Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 0)
            piece(text, isLast = true)
        }

        override fun dies() = link.lose()
    }
}

private abstract class Scripted(
    private val test: TestScope,
    protected val rig: ClientRig,
    protected val origin: Origin,
) : OneAtATime {
    override val http: HttpClient get() = rig.http
    override val url: String = "$origin/x"

    override fun pass(time: Duration) = test.pass(rig, time)

    protected abstract fun up()

    override fun comesUp() {
        up()
        test.runCurrent()
    }
}
