@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.transport
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readCopyOrNull
import com.ditchoom.transport.sansio.Frames
import com.ditchoom.transport.sansio.body
import com.ditchoom.transport.sansio.finish
import com.ditchoom.transport.sansio.send
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Every byte a connection's pump holds comes from the buffer factory the connection was given (a watched or audited factory sees all
 * of it), never from the shared pool beside it. A pump that took its receive chunks from the shared pool left runs out of it that no
 * test's factory could count: on wasm, linear memory that never goes back.
 */
class PumpMemoryTests {
    private class CountingFactory(
        private val real: BufferFactory,
    ) : BufferFactory {
        val chunks = AtomicInt(0)

        override val allocatesNativeMemory: Boolean get() = real.allocatesNativeMemory

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            if (size == TransportConfig.Default.io.readBufferSize) chunks.fetchAndIncrement().let { }
            return real.allocate(size, byteOrder)
        }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = real.wrap(array, byteOrder)
    }

    @Test
    fun aDialledLinkPumpTakesItsReceiveChunksFromTheInjectedFactory() =
        runTest {
            val net = FakeNetwork(this)
            val server = serveSilently(net)
            val factory = CountingFactory(BufferFactory.managed())
            val frames = Frames()
            val session = Session(frames, Limits.Default, Reconnect.Never)
            val config = TransportConfig.Default.withBufferFactory(factory)
            val closed = async { session.runOn(net.transport(Dial(FAKE_SERVER, server.port()), ClientTls.Plaintext, config = config)) }
            session.send(frames, body("hello"))
            session.finish(frames)
            withTimeout(10.seconds) { closed.await() }
            server.close()
            assertTrue(factory.chunks.load() > 0, "the pump's receive chunks came from the shared pool, not the injected factory")
        }

    @Test
    fun anAcceptedLinkPumpTakesItsReceiveChunksFromTheInjectedFactory() =
        runTest {
            val net = FakeNetwork(this)
            val factory = CountingFactory(BufferFactory.managed())
            val frames = Frames()
            val served = CompletableDeferred<Unit>()
            val server = net.server()
            val accepted = net.bindLoopback(server)
            launch {
                accepted.collect { connection ->
                    val session = Session(frames, Limits.Default, Reconnect.Never)
                    session.runOn(connection.asTestConnection().transport(TransportConfig.Default.withBufferFactory(factory)))
                    served.complete(Unit)
                }
            }
            val client = net.client(TransportConfig.Default)
            client.open(Dial(FAKE_SERVER, server.port()))
            client.write { writeInt(5) }.orThrow()
            client.write { writeText("hello") }.orThrow()
            withTimeout(10.seconds) { while (!frames.events.receive().startsWith("got hello")) Unit }
            client.close()
            withTimeout(10.seconds) { served.await() }
            server.close()
            assertTrue(factory.chunks.load() > 0, "the accepted pump's receive chunks came from the shared pool, not the injected factory")
        }

    private suspend fun CoroutineScope.serveSilently(net: FakeNetwork): PlatformTcpListener {
        val server = net.server()
        val accepted = net.bindLoopback(server)
        launch {
            accepted.collect { client ->
                while (true) (client.readCopyOrNull() ?: break).freeIfNeeded()
                client.close()
            }
        }
        return server
    }
}
