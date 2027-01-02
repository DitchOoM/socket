@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import android.os.Looper
import com.ditchoom.address.Dial
import com.ditchoom.io.Deadline
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.onAndroidMainThread
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.bytesOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Callable
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The deprecated read on the Android main thread, which reads off it, cancelled after its bytes were read and before it
 * is back on the main thread to take them: they are the next read's, whichever verb, plain and over TLS.
 */
class MainThreadCancelledReadTests {
    /** Fake Android's main thread; while [held], what resumes there waits in [resumed] to be let go by hand. */
    private class Main : CoroutineDispatcher() {
        @Volatile
        var held = false
        val resumed = LinkedBlockingQueue<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            if (held) resumed.put(block) else Looper.main.execute(block)
        }
    }

    private val main = Main()

    private fun cancelledAsBytesArrive(
        client: TcpConnection,
        sendFirst: suspend () -> Unit,
    ) = runBlocking {
        assertTrue(Looper.main.submit(Callable { onAndroidMainThread() }).get(), "the main thread is not faked")
        val reading: Job =
            Looper.main
                .submit(
                    Callable {
                        // Undispatched: it has asked for its bytes, off the main thread, when this returns.
                        CoroutineScope(
                            main,
                        ).launch(start = CoroutineStart.UNDISPATCHED) { client.read(Deadline.Within(30.seconds)) { skip() } }
                    },
                ).get()
        main.held = true
        sendFirst()
        val resumption = main.resumed.poll(20, TimeUnit.SECONDS) ?: error("the read never came back with its bytes")
        reading.cancel()
        main.held = false
        Looper.main.execute(resumption)
        withTimeout(20.seconds) { reading.join() }
        assertTrue(reading.isCancelled)
    }

    private suspend fun scoped(client: TcpConnection): String =
        withContext(main) { withTimeout(20.seconds) { client.read { readString() }.fold({ it }, { error("failed: $it") }) } }

    private val verbs = listOf("scoped" to ::scoped)

    @Test
    fun overPlainTcpTheBytesAreTheNextReads() =
        runBlocking {
            for ((verb, read) in verbs) {
                val server = PlatformTcpListener.allocate()
                val accepted = CompletableDeferred<TcpConnection>()
                val flow = server.bindLoopback()
                val serving = launch(Dispatchers.Default) { flow.collect { accepted.complete(it.asTestConnection()) } }
                val client = TcpConnection.allocate()
                client.open(Dial("127.0.0.1", server.port()))
                val peer = withTimeout(10.seconds) { accepted.await() }
                try {
                    cancelledAsBytesArrive(client.asTestConnection()) { peer.write(bytesOf("first")).fold({ }, { error("$it") }) }
                    peer.write(bytesOf("second")).fold({ }, { error("$it") })
                    assertEquals("first", read(client.asTestConnection()), verb)
                    assertEquals("second", read(client.asTestConnection()), verb)
                } finally {
                    client.close()
                    peer.closeInBackground()
                    server.close()
                    serving.cancel()
                }
            }
        }

    @Test
    fun overTlsTheBytesAreTheNextReads() =
        runBlocking {
            for ((verb, read) in verbs) {
                val server = startAlpnTlsServer(ServerAlpn.Absent)
                val client =
                    TcpConnection
                        .connect(
                            Dial("127.0.0.1", server.port),
                            TlsConfig.Insecure,
                            config = TransportConfig.Default.leaked().withConnectTimeout(10.seconds),
                        ).orReturn {
                            error("no connection: $it")
                        }
                try {
                    cancelledAsBytesArrive(client) { client.write(bytesOf("first")).fold({ }, { error("$it") }) }
                    client.write(bytesOf("second")).fold({ }, { error("$it") })
                    assertEquals("first", read(client), verb)
                    assertEquals("second", read(client), verb)
                } finally {
                    client.closeInBackground()
                    server.close()
                }
            }
        }

    /** A close after it: what was kept goes back, and the next read says the link is closed. */
    @Test
    fun aCloseAfterItIsAClose() =
        runBlocking {
            val server = startAlpnTlsServer(ServerAlpn.Absent)
            val client =
                TcpConnection
                    .connect(
                        Dial("127.0.0.1", server.port),
                        TlsConfig.Insecure,
                        config = TransportConfig.Default.leaked().withConnectTimeout(10.seconds),
                    ).orReturn {
                        error("no connection: $it")
                    }
            cancelledAsBytesArrive(client) { client.write(bytesOf("first")).fold({ }, { error("$it") }) }
            client.closeInBackground()
            assertEquals<Any>(LinkFailures.weClosed, client.read { }.fold({ error("read") }, { it }))
            server.close()
        }
}
