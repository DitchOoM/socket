@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(ExperimentalCoroutinesApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.Scheme
import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.http.h1.Http1Protocol
import com.ditchoom.http.h2.Http2Protocol
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.recordingOf
import com.ditchoom.sansio.testkit.replayTest
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * What the pooled client just recorded is replayed at once, and must follow the recording exactly: over HTTP/1.1 and HTTP/2, for seeds of
 * calls begun together, callers that give up, resets and goodbyes of both sides, silence and links that are lost. An input of a machine
 * that its recording does not have shows here as the first difference.
 */
@OptIn(RecordsRealBytes::class)
class JustRecordedReplaysTest {
    private val memory = BufferFactory.managed()

    private fun assertReplays(
        name: String,
        recorder: Recorder<com.ditchoom.sansio.FromStart>,
        protocol: Protocol,
    ) {
        val file = recorder.recording().encode(memory, protocol.name, RealBytesOnCi.Allow)
        try {
            replayTest(recordingOf(file), protocol, memory) { played ->
                try {
                    played.assertSameAsRecorded()
                } catch (e: AssertionError) {
                    throw AssertionError("$name: ${e.message}", e)
                }
            }
        } finally {
            recorder.release()
        }
    }

    private inner class Scene(
        private val test: TestScope,
        private val origin: Origin,
        url: String,
        val random: Random,
    ) {
        val recorder = Recorder(8.MiB, WhenFull.Stop)
        val rig = ClientRig(memory = memory, settings = { it.withReplay(recorder) })
        private val target = url
        val calls = ArrayList<Job>()

        fun begin(count: Int) {
            repeat(count) {
                val upload = random.nextInt(3) == 0
                calls +=
                    test.launch {
                        val request = HttpRequest.of(if (upload) Method.Post else Method.Get, target)
                        val _ =
                            rig.http.send(
                                if (upload) {
                                    request.withContent(
                                        HttpContent.of(Bodies.PlainText, "x".repeat(random.nextInt(1, 40))),
                                    )
                                } else {
                                    request
                                },
                                Bodies.Text,
                            )
                    }
            }
            test.runCurrent()
        }

        fun giveUp() {
            calls.filter { it.isActive }.randomOrNull(random)?.cancel()
            // Now and then the lane sees two give up at once.
            if (random.nextBoolean()) calls.filter { it.isActive }.randomOrNull(random)?.cancel()
            test.runCurrent()
        }

        fun newLinks(): List<MachineHarness> {
            val net = rig.net(origin)
            return buildList { while (net.waiting > 0) add(net.open()) }.also { test.runCurrent() }
        }

        suspend fun end() {
            if (random.nextBoolean()) {
                val bye = test.async { rig.http.shutdown(Shutdown.Graceful(5.seconds)) }
                test.runCurrent()
                newLinks()
                for (call in calls) call.cancel()
                test.pass(rig, 6.seconds)
                bye.await().let { }
            } else {
                rig.cut().let { }
            }
            for (call in calls) call.cancel()
            test.runCurrent()
        }
    }

    private suspend fun TestScope.http2(seed: Int): Set<Int> {
        val scene = Scene(this, A, "https://a.test/x", Random(seed))
        val random = scene.random
        val peers = ArrayList<Http2Peer>()
        val links = HashMap<Http2Peer, MachineHarness>()
        val open = ArrayList<Pair<Http2Peer, Int>>()
        val wrote = HashSet<Int>()

        fun look() {
            for (link in scene.newLinks()) {
                val peer = Http2Peer(link)
                links[peer] = link
                peers += peer
                peer.hello(Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 3L)
                runCurrent()
            }
            peers.removeAll { links.getValue(it).isEnded }
            open.removeAll { it.first !in peers }
            for (peer in peers) {
                for (f in peer.frames()) {
                    wrote += f.type
                    when (f.type) {
                        Http2Peer.HEADERS -> open += peer to f.stream
                        Http2Peer.RST_STREAM -> open.remove(peer to f.stream)
                        Http2Peer.PING -> if (random.nextBoolean()) peer.pong(f)
                    }
                }
            }
            runCurrent()
        }
        repeat(30) {
            when (random.nextInt(10)) {
                0, 1, 2 -> scene.begin(random.nextInt(1, 4))
                3, 4 -> scene.giveUp()
                5, 6 -> open.randomOrNull(random)?.let { one -> one.first.head(one.second, end = true).also { open.remove(one) } }
                7 ->
                    open.randomOrNull(random)?.let { one ->
                        one.first
                            .head(one.second)
                            .also { one.first.data(one.second, "part") }
                            .also { open.remove(one) }
                    }
                8 ->
                    if (random.nextInt(4) ==
                        0
                    ) {
                        peers.removeLastOrNull()?.let { p -> p.finish().also { open.removeAll { it.first === p } } }
                    } else {
                        open.randomOrNull(random)?.let { one -> one.first.rst(one.second, 8).also { open.remove(one) } }
                    }
                else -> pass(scene.rig, random.nextInt(1, 12).seconds)
            }
            runCurrent()
            look()
        }
        scene.end()
        for (peer in links.keys) wrote += peer.frames().map { it.type }
        assertReplays("HTTP/2 seed $seed", scene.recorder, Http2Protocol(memory, scheme = Scheme.Https))
        return wrote
    }

    private suspend fun TestScope.http1(seed: Int) {
        val scene = Scene(this, PLAIN, "http://plain.test/x", Random(seed))
        val random = scene.random
        val links = ArrayList<MachineHarness>()
        repeat(30) {
            when (random.nextInt(10)) {
                0, 1, 2 -> scene.begin(random.nextInt(1, 4))
                3, 4 -> scene.giveUp()
                5, 6 ->
                    links.randomOrNull(random)?.let {
                        if (it.writtenBytes().remaining() >
                            0
                        ) {
                            it.feed("HTTP/1.1 200 OK\r\ncontent-length: 2\r\n\r\nok")
                        }
                    }
                7 ->
                    links.randomOrNull(random)?.let {
                        if (it.writtenBytes().remaining() >
                            0
                        ) {
                            it.feed("HTTP/1.1 200 OK\r\ncontent-length: 9\r\n\r\npart")
                        }
                    }
                8 -> if (random.nextInt(3) == 0) links.removeLastOrNull()?.finish()
                else -> pass(scene.rig, random.nextInt(1, 12).seconds)
            }
            runCurrent()
            links += scene.newLinks()
            links.removeAll { it.isEnded }
        }
        scene.end()
        assertReplays("HTTP/1.1 seed $seed", scene.recorder, Http1Protocol(memory))
    }

    @Test
    fun whatAnHttp2ClientJustRecordedReplaysExactly() =
        runTest {
            val wrote = HashSet<Int>()
            for (seed in 0 until SEEDS) wrote += http2(seed)
            assertTrue(
                wrote.containsAll(listOf(Http2Peer.RST_STREAM, Http2Peer.PING, Http2Peer.GOAWAY)),
                "the seeds hold the client's own resets, pings and goodbyes: $wrote",
            )
        }

    @Test
    fun whatAnHttp1ClientJustRecordedReplaysExactly() = runTest { for (seed in 0 until SEEDS) http1(seed) }

    private companion object {
        const val SEEDS = 60
    }
}
