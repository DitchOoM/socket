@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.readEach
import com.ditchoom.io.writeFully
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamClosedException
import com.ditchoom.quic.readEach
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * A stream's read buffer is taken when its inbox is made, by the first read, and goes back to the connection's idle slot or is
 * freed by whoever lets the stream go or by the connection's end. These are the orders in which a first read leaves its inbox
 * where neither finds it, each forced on a connection whose loop runs only when the test lets it:
 *
 *  - the read of a caller on a main thread (which hands its work to the loop) parks and is cancelled before the loop first looked
 *    at its inbox: the loop finds nothing waiting, and the connection's end must still find the inbox;
 *  - the read finds the stream's half already stopped, after its inbox (and so its buffer) was made, and raises.
 */
class ReadBufferHoldVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    private fun payload() =
        BufferFactory.Default.allocate(PAYLOAD.bytes).apply {
            repeat(PAYLOAD) { writeByte(it.toByte()) }
            resetForRead()
        }

    private suspend fun receiveOf(server: CoreConnection): CoreReceiveStream =
        when (val it = PublicStreams(server, server.codes).incoming(server.halves.accept())) {
            is CoreReceiveStream -> it
            is CoreBidiStream -> it.receive
        }

    /** The server's read buffers that no one freed, named by where they were made. */
    private fun FreeCountingFactory.unfreedReads(): List<String> = edgeBuffers().filter { it.frees.get() == 0 }.map { it.toString() }

    @Test
    fun aFirstReadCancelledBeforeTheLoopLookedAtItLeavesNoReadBufferOnceTheConnectionEnds() {
        val factory = FreeCountingFactory(BufferPool.io, sites = setOf(FreeCountingFactory.Site.IdleRead))
        VirtualPair.with(options, serverFactory = factory) { pair ->
            val server = pair.accept()
            launch {
                val stream = pair.client.connection.openStream()
                stream.writeFully(payload(), 1.hours)
            }
            var receive: CoreReceiveStream? = null
            launch { receive = receiveOf(server) }
            pair.runUntil { receive != null }
            // The read parks (nothing runs the loop, so it waits for its first look) and its caller is cancelled before that look.
            val read = launch(SomeMain, start = CoroutineStart.UNDISPATCHED) { receive!!.readEach { } }
            read.cancel()
            pair.runUntil { read.isCompleted }
            launch { pair.client.connection.close(QuicError.NoError) }
            pair.runUntil { server.end() is EdgeEnd.Ended }
            server.edge.giveUp()
            assertEquals(
                emptyList(),
                factory.unfreedReads(),
                "a read buffer the cancelled first read's inbox took is still out after the end",
            )
        }
    }

    @Test
    fun aFirstReadOfAStreamWhoseHalfWasStoppedRaisesAndLeavesNoReadBuffer() {
        val factory = FreeCountingFactory(BufferPool.io, sites = setOf(FreeCountingFactory.Site.IdleRead))
        VirtualPair.with(options, serverFactory = factory) { pair ->
            val server = pair.accept()
            launch {
                val stream = pair.client.connection.openStream()
                stream.writeFully(payload(), 1.hours)
            }
            var receive: CoreReceiveStream? = null
            launch { receive = receiveOf(server) }
            pair.runUntil { receive != null }
            receive!!.seam.stop(QuicAppErrorCode(STOP_CODE))
            var failure: Throwable? = null
            launch {
                failure = runCatching { receive!!.seam.readEach { } }.exceptionOrNull()
            }
            pair.runUntil { failure != null }
            assertTrue(failure is QuicStreamClosedException, "a read of a stopped stream raises: $failure")
            launch { pair.client.connection.close(QuicError.NoError) }
            pair.runUntil { server.end() is EdgeEnd.Ended }
            server.edge.giveUp()
            assertEquals(
                emptyList(),
                factory.unfreedReads(),
                "a read buffer the refused first read's inbox took is still out after the end",
            )
        }
    }

    /** A main dispatcher that runs what it is given where it stands: a read made on it is handed to the loop, never run by its caller. */
    private object SomeMain : MainCoroutineDispatcher() {
        override val immediate: MainCoroutineDispatcher get() = this

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = block.run()
    }

    private companion object {
        const val PAYLOAD = 100
        const val STOP_CODE = 5L
    }
}
