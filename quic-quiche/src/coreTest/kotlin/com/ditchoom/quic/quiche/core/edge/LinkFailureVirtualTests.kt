@file:OptIn(InternalIoApi::class, InternalQuicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.managed
import com.ditchoom.io.ByteLink
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.ReadRoom
import com.ditchoom.io.writeAll
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicLinkedStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What a link's pump, or the factory under it, throws while the connection answers the pump: that stream fails and its pump hears
 * why, nothing it took stays out, and the connection and its other streams go on. The rest of the operation tier is
 * [CoreFailureTierTests]'.
 */
class LinkFailureVirtualTests {
    @Test
    fun aPumpWhoseRoomThrowsFailsItsStreamAlone() =
        linkFails { planted, _, link ->
            link.read(
                object : ReadRoom {
                    override fun take(): WriteBuffer = throw planted
                },
                Told(),
            )
        }

    @Test
    fun aPumpThatThrowsAtItsBytesFailsItsStreamAlone() =
        linkFails { planted, _, link -> link.read(BufferFactory.deterministic().allocate(8.bytes), Told(bytes = planted)) }

    /** Memory quiche cannot write to is read through a copy of the factory's, which refuses it. */
    @Test
    fun aFactoryThatRefusesTheCopyOfAReadFailsItsStreamAlone() =
        linkFails { _, factory, link ->
            factory.armed = true
            link.read(BufferFactory.managed().allocate(8.bytes), Told())
        }

    /** The copy is there and the pump's own memory refuses the bytes: the copy goes back. */
    @Test
    fun aPumpWhoseMemoryRefusesTheBytesFailsItsStreamAlone() =
        linkFails { planted, _, link -> link.read(RefusesBytes(planted, BufferFactory.managed().allocate(8.bytes)), Told()) }

    @Test
    fun aFactoryThatRefusesTheCopyOfAWriteFailsItsStreamAlone() =
        linkFails { _, factory, link ->
            factory.armed = true
            val managed = BufferFactory.managed().allocate(4.bytes)
            repeat(4) { managed.writeByte(1) }
            managed.resetForRead()
            link.writeAll(listOf(managed), Told())
        }

    @Test
    fun aPumpThatThrowsAtItsWriteFailsItsStreamAlone() =
        linkFails { planted, _, link -> link.writeAll(listOf(oneByte()), Told(written = planted)) }

    /**
     * A link whose [call], made before the server's echo of its first byte is there, meets what throws. The answer to a read comes
     * in the connection's walk over its streams, the answer to a write in the pump's own step.
     */
    private fun linkFails(call: suspend (Exception, RefusingFactory, ByteLink) -> Unit) {
        val planted = IllegalStateException("planted under a link")
        val factory = RefusingFactory(planted)
        VirtualPair.with(OPTIONS, clientFactory = factory) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val serving =
                launch {
                    server.acceptEachStream {
                        val stream = this as QuicStream
                        while (stream.receive.seam
                                .read { it.position(it.limit()) }
                                .fold({ true }, { false })
                        ) {
                            stream.send.seam.write(oneByte(), SendEnd.More)
                        }
                    }
                }
            var linked: QuicStream? = null
            var failure: Exception? = null
            val before = factory.unfreed()
            launch {
                val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
                linked = stream
                try {
                    (stream as QuicLinkedStream).onLink { link ->
                        coroutineScope {
                            // First on the lane, so a read waits when the echo of the byte arrives.
                            launch { call(planted, factory, link) }
                            launch { link.writeAll(listOf(oneByte()), Told()) }
                        }
                    }
                } catch (thrown: IllegalStateException) {
                    failure = thrown
                }
            }
            pair.runUntil { failure != null || pair.client.connection.end() is EdgeEnd.Ended }
            factory.armed = false
            assertIs<EdgeEnd.Open>(pair.client.connection.end(), "the connection did not end")
            assertTrue(failure === planted || failure?.cause === planted, "the pump got the planted exception: $failure")
            pair.runFor(pair.oneWay * 4)
            assertEquals(before, factory.unfreed(), "what the call took from the factory is back")
            assertEquals(PlainState.Done, (linked as CoreBidiStream).plainState(), "nobody has the failed stream")
            var answered = 0
            launch {
                val healthy = client.open().getOrElse { throw AssertionError("no stream: $it") }
                assertIs<StreamWrite.Written>(healthy.send.seam.write(oneByte(), SendEnd.More))
                healthy.receive.seam.read { answered = it.remaining() }
            }
            pair.runUntil { answered == 1 }
            serving.cancel()
        }
        assertEquals(0, factory.unfreed(), "the connection's end gives everything back")
    }

    /** A pump's answers, of which one throws when it is told to. */
    private class Told(
        private val bytes: Exception? = null,
        private val written: Exception? = null,
    ) : LinkReads,
        LinkWrites {
        override fun bytes(count: Int) {
            if (bytes != null) throw bytes
        }

        override fun finished() = Unit

        override fun written() {
            if (written != null) throw written
        }

        override fun ended(end: End) = Unit
    }

    private class RefusesBytes(
        private val planted: Exception,
        private val real: PlatformBuffer,
    ) : WriteBuffer by real {
        override fun set(
            index: Int,
            source: ReadBuffer,
            sourceOffset: Int,
            length: Int,
        ): Unit = throw planted
    }

    private companion object {
        val OPTIONS =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withPmtuDiscovery(PmtuDiscovery.Off)
                .withIncomingStreams(IncomingStreams.Accept())

        fun oneByte(): PlatformBuffer =
            BufferFactory.deterministic().allocate(1.bytes).apply {
                writeByte(1)
                resetForRead()
            }
    }
}
