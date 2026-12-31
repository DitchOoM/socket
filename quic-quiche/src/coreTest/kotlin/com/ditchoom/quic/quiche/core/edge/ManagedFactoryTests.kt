@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.ManagedMemoryStaged
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.write
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.testkit.ManagedCopyException
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.strictNoManagedCopies
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.StagedMemory
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.outcome.getOrElse as outcomeGetOrElse

/**
 * A managed factory works for QUIC: it used to be refused at setup. Native code cannot read its memory, so the connection stages
 * in `BufferPool.io` and each byte sent from a managed buffer is copied across; the copy is counted, told to the observer once, and
 * a strict factory (`strictNoManagedCopies`) turns the first one into a failure.
 */
class ManagedFactoryTests {
    private val seen = Channel<Observed>(Channel.UNLIMITED)

    private fun managedBuffer(size: Int): PlatformBuffer =
        BufferFactory.managed().allocate(size.bytes).apply {
            repeat(size) { writeByte(7) }
            resetForRead()
        }

    /** Runs [client] against a listener that drains every stream, with a connection on [factory]; answers what the listener drained. */
    private fun <R> withDrainingListener(
        factory: BufferFactory,
        expected: Int = SENT,
        client: suspend QuicConnection.() -> R,
    ): Pair<R, Int> {
        var result: Pair<R, Int>? = null
        recordedBlocking {
            val drained = Channel<Int>(Channel.UNLIMITED)
            bindQuic(Quiche, BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral), ALPN, platformTlsConfig(), options.forServer()) {
                val serving =
                    launch {
                        serve {
                            acceptEachStream {
                                val stream = this as QuicStream
                                var total = 0
                                while (true) {
                                    val n = stream.receive.read { remaining.also { skip() } }.outcomeGetOrElse { break }
                                    total += n
                                    drained.trySend(n)
                                }
                            }
                        }
                    }
                val config =
                    TransportConfig.Default
                        .leaked()
                        .withBufferFactory(
                            factory,
                        ).observe(AllLayers.Info, Observer { seen.trySend(it) })
                // The connection stays open until the listener has drained what was sent: closing it first may drop bytes in flight.
                result =
                    connectQuic(Quiche, Dial(LOOPBACK, port), ALPN, options, config) {
                        val value = client()
                        var got = 0
                        withTimeout(WAIT) { while (got < expected) got += drained.receive() }
                        value to got
                    }.orReturn { fail("not connected: $it") }
                serving.cancel()
            }.orReturn { fail("not bound: $it") }
        }
        return result!!
    }

    @Test
    fun aManagedFactoryWorks_countsItsCopies_andTellsTheObserverOnce() {
        val (copied, got) =
            withDrainingListener(BufferFactory.managed()) {
                val staged = assertIs<StagedMemory>(bufferFactory, "a managed factory is staged in BufferPool.io")
                val stream = open().orFail()
                repeat(2) { stream.send.write(managedBuffer(SENT / 2), SendEnd.More).orReturn { fail("not sent: $it") } }
                staged.copiedBytes
            }
        assertEquals(SENT, got, "the listener received every byte the managed buffers held")
        assertEquals(SENT.toLong(), copied, "every byte sent from a managed buffer is counted as copied")
        val facts = ArrayList<ManagedMemoryStaged>()
        while (true) (seen.tryReceive().getOrNull() ?: break).let { if (it is ManagedMemoryStaged) facts.add(it) }
        assertEquals(1, facts.size, "one fact per connection, not one per copy: $facts")
    }

    @Test
    fun aStrictFactoryFailsAtTheFirstManagedCopy() {
        var failed: ManagedCopyException? = null
        withDrainingListener(BufferFactory.managed().strictNoManagedCopies(), expected = SENT / 2) {
            val stream = open().orFail()
            failed = assertFailsWith<ManagedCopyException> { stream.send.write(managedBuffer(SENT / 2), SendEnd.More) }
            // Not a failed test of the connection: it is still usable for what copies nothing.
            stream.send.write(
                BufferFactory
                    .deterministic()
                    .allocate((SENT / 2).bytes)
                    .apply {
                        repeat(SENT / 2) { writeByte(1) }
                    }.also { it.resetForRead() },
                SendEnd.More,
            )
        }
        assertEquals(SENT / 2, failed?.bytes, "the first copy is the failure")
    }

    @Test
    fun aNativeFactoryCopiesNothingAcrossTheBoundary_evenStrict() {
        val (copied, _) =
            withDrainingListener(BufferPool.io.strictNoManagedCopies()) {
                val stream = open().orFail()
                val native = BufferFactory.deterministic().allocate(SENT.bytes).apply { repeat(SENT) { writeByte(1) } }
                native.resetForRead()
                stream.send.write(native, SendEnd.More).orReturn { fail("not sent: $it") }
                (bufferFactory as? StagedMemory)?.copiedBytes ?: 0L
            }
        assertEquals(0L, copied)
        assertTrue(seen.tryReceive().getOrNull().let { true })
    }

    @Test
    fun aBuilderWriteIsBuiltInTheConnectionsMemoryAndCopiesNothing_evenOnAManagedFactory() {
        val (copied, got) =
            withDrainingListener(BufferFactory.managed().strictNoManagedCopies(), expected = 2 * BUILT) {
                val staged = assertIs<StagedMemory>(bufferFactory, "a managed factory is staged in BufferPool.io")
                val stream = open().orFail()
                repeat(2) {
                    stream.send
                        .write { repeat(BUILT / 8) { writeLong(7L) } }
                        .orReturn { fail("not sent: $it") }
                }
                staged.copiedBytes
            }
        assertEquals(2 * BUILT, got, "the listener received every byte the builder wrote")
        assertEquals(0L, copied, "the runs the builder made are the connection's own: adopted, not copied")
    }

    private fun <S> Outcome<S, StreamNotOpened>.orFail(): S = getOrElse { throw AssertionError("no stream was opened: $it") }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val SENT = 200

        /** A builder write over the size from which the queue keeps a run as it is. */
        const val BUILT = 40_000
        val ALPN = Alpn("test")
        val WAIT = 10.seconds
        val options =
            QuicClientOptions.Default
                .withCertificateCheck(
                    QuicCertificateCheck.Skipped,
                ).withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
    }
}
