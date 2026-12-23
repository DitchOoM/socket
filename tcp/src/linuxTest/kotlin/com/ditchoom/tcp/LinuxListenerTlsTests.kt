@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.LocalPort
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** What a TLS listener's connections share is freed with the listener, whatever happens while its bind makes it. */
class LinuxListenerTlsTests {
    private val at = BindTo.loopback(LocalPort.Ephemeral)

    private fun listener(whenMade: (LinuxTcpListener) -> Unit): Pair<LinuxTcpListener, CompletableDeferred<LinuxServerTls>> {
        val made = CompletableDeferred<LinuxServerTls>()
        lateinit var listener: LinuxTcpListener
        listener =
            LinuxTcpListener(TcpConfig.server(TransportConfig.Default.leaked(), testServerTls()), Dispatchers.Default) { config ->
                LinuxServerTls.of(config).also {
                    made.complete(it)
                    whenMade(listener)
                }
            }
        return listener to made
    }

    @Test
    fun aBindCancelledAsItsTlsIsMadeFreesIt() =
        runTest {
            val caller = CompletableDeferred<() -> Unit>()
            val (listener, made) = listener { caller.getCompleted()() }
            var bound = false
            val binding =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    val job = coroutineContext.job
                    caller.complete { job.cancel() }
                    listener.bind(at)
                    bound = true
                }
            binding.join()
            assertEquals(false, bound, "the cancelled bind answered")
            assertFalse(made.await().hold(), "what the connections would have shared is still held")
        }

    @Test
    fun aListenerClosedWhileItsTlsIsMadeFreesIt() =
        runTest {
            val (listener, made) = listener { runBlocking { it.close() } }
            listener.bind(at)
            assertFalse(made.await().hold(), "what the connections would have shared is still held")
        }

    @Test
    fun aClosedListenerLetsGoOnce() =
        runTest {
            val (listener, made) = listener { }
            listener.bind(at)
            val tls = made.await()
            assertEquals(true, tls.hold(), "a bound listener holds it")
            listener.close()
            listener.close()
            assertEquals(true, tls.hold(), "the connection's hold went with the listener's")
            tls.release()
            tls.release()
            assertFalse(tls.hold())
        }
}
