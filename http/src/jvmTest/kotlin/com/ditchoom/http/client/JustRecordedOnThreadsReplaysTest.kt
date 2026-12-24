@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Scheme
import com.ditchoom.http.Status
import com.ditchoom.http.Url
import com.ditchoom.http.Versions
import com.ditchoom.http.client.contract.ScriptNet
import com.ditchoom.http.h1.Http1Protocol
import com.ditchoom.http.h2.Http2Protocol
import com.ditchoom.http.h2.server.serveHttp2
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Handed
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import com.ditchoom.sansio.testkit.recordingOf
import com.ditchoom.sansio.testkit.replayTest
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.transport
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [JustRecordedReplaysTest] with callers, connections and a server on real threads: whatever the threads did in this run, the recording has
 * it in the order the machine saw it, and its replay follows it exactly.
 */
@OptIn(RecordsRealBytes::class)
class JustRecordedOnThreadsReplaysTest {
    private suspend fun TcpConnection.answersHttp11() {
        var request = ""
        readEach {
            request += readString()
            while (true) {
                val end = request.indexOf("\r\n\r\n")
                if (end < 0) return@readEach
                request = request.substring(end + 4)
                write { writeText("HTTP/1.1 200 OK\r\ncontent-length: 2\r\n\r\nok") }.let { }
            }
        }.let { }
    }

    private fun recorded(
        version: HttpVersion,
        seed: Int,
        protocol: Protocol,
    ) {
        val memory = BufferFactory.managed()
        val recorder = Recorder(64.MiB, WhenFull.Stop)
        val random = Random(seed)
        val net = ScriptNet.Loopback
        runBlocking(Dispatchers.Default) {
            connectionScope(net.config) {
                val owner = this
                coroutineScope {
                    val serving = Job(coroutineContext[Job])
                    val at =
                        net.serve(CoroutineScope(coroutineContext + serving), owner) {
                            if (version == HttpVersion.Http11) return@serve answersHttp11()
                            owner
                                .serveHttp2(transport(net.config), net.server) {
                                    respond(
                                        ResponseHead(Status(200), HttpVersion.Http2, Fields.Empty),
                                    ) { write { writeText("ok") }.let { } }
                                }.let { }
                        }
                    val http =
                        owner.httpClientOn(HttpSettings.Default.withVersions(Versions.Only(version)).withReplay(recorder), net.reach)
                    val url = Url.Http(at, RequestTarget("/x"))
                    val leaves = List(CALLS) { if (random.nextInt(3) == 0) random.nextInt(1, 40) else 0 }
                    coroutineScope {
                        for (yields in leaves) {
                            val call = launch { http.send(HttpRequest.of(Method.Get, url), Bodies.Text).let { } }
                            if (yields > 0) {
                                launch {
                                    repeat(yields) { yield() }
                                    call.cancel()
                                }
                            }
                        }
                    }
                    http.shutdown(if (seed % 2 == 0) Shutdown.Graceful() else Shutdown.Immediate).let { }
                    serving.cancel()
                }
            }
        }
        val recording = recorder.recording()
        assertEquals(Handed.Whole, recording.handed)
        val file = recording.encode(memory, protocol.name, RealBytesOnCi.Allow)
        try {
            replayTest(recordingOf(file), protocol, memory) { played ->
                try {
                    played.assertSameAsRecorded()
                } catch (e: AssertionError) {
                    throw AssertionError("$version seed $seed: ${e.message}", e)
                }
            }
        } finally {
            recorder.release()
        }
    }

    @Test
    fun overHttp2() {
        for (seed in 0 until SEEDS) recorded(HttpVersion.Http2, seed, Http2Protocol(BufferFactory.managed(), scheme = Scheme.Http))
    }

    @Test
    fun overHttp11() {
        for (seed in 0 until SEEDS) recorded(HttpVersion.Http11, seed, Http1Protocol(BufferFactory.managed()))
    }

    private companion object {
        const val SEEDS = 20
        const val CALLS = 60
    }
}
