package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseLinger
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.write
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Every end of a connection's block that reports no error takes what [QuicCloseLinger] says, whoever ends it (a client, or a server's handler)
 * and however the block ended (returned, cancelled, or a throw that finishes): with a peer that is gone, so that what was written is never
 * acknowledged. Measured on virtual time.
 */
class BlockEndFollowsCloseLingerVirtualTests {
    private enum class Closer { Client, Server }

    private enum class How { Returned, Cancelled, ClosedAs }

    private fun acked(): QuicCloseLinger = QuicCloseLinger.UntilAcked

    private fun peerDone(bound: Duration): QuicCloseLinger =
        (QuicCloseLinger.UntilPeerDone.of(bound) as QuicCloseLinger.UntilPeerDone.Made.Ok).linger

    @Test
    fun aClientBlockThatReturnedFollowsTheLinger() = everyLinger(Closer.Client, How.Returned)

    @Test
    fun aClientBlockThatWasCancelledFollowsTheLinger() = everyLinger(Closer.Client, How.Cancelled)

    /** The common block form ends a returned, cancelled or finishing block with this one call. */
    @Test
    fun aClientGracefulEndOfABlockFollowsTheLinger() = everyLinger(Closer.Client, How.ClosedAs)

    @Test
    fun aServerHandlerThatReturnedFollowsTheLinger() = everyLinger(Closer.Server, How.Returned)

    @Test
    fun aServerHandlerThatWasCancelledFollowsTheLinger() = everyLinger(Closer.Server, How.Cancelled)

    @Test
    fun aServerGracefulEndOfAHandlerFollowsTheLinger() = everyLinger(Closer.Server, How.ClosedAs)

    /** A graceful close that names its time keeps it, 10 s included, whatever the linger says. */
    @Test
    fun anExplicitGracefulCloseKeepsItsOwnTimeWhateverTheLingerSays() {
        for (how in listOf<suspend (CoreQuicConnection) -> Unit>(
            { it.closeAs(Shutdown.Graceful(10.seconds), CloseAsker.App, UnfinishedWhy.Immediate).let { } },
            { it.closeAs(Shutdown.Graceful(), CloseAsker.App, UnfinishedWhy.Immediate).let { } },
            { it.close(QuicAppErrorCode(0), "", 10.seconds).let { } },
        )) {
            val took = takesWith(QuicCloseLinger.Immediate, Closer.Client, how)
            assertTrue(took in 9.5.seconds..10.5.seconds, "an explicit ten seconds under an Immediate linger: took $took")
        }
        val shorter =
            takesWith(QuicCloseLinger.Immediate, Closer.Server) {
                it.closeAs(Shutdown.Graceful(4.seconds), CloseAsker.App, UnfinishedWhy.Immediate).let { }
            }
        assertTrue(shorter in 3.5.seconds..4.5.seconds, "an explicit four seconds: took $shorter")
    }

    private fun everyLinger(
        closer: Closer,
        how: How,
    ) {
        val immediate = takes(QuicCloseLinger.Immediate, closer, how)
        assertTrue(immediate < 1.seconds, "Immediate: no wait, took $immediate")
        val bounded = takes(peerDone(3.seconds), closer, how)
        assertTrue(bounded in 2.5.seconds..3.5.seconds, "UntilPeerDone(3 s): took $bounded")
        val default = takes(acked(), closer, how)
        assertTrue(default in 9.5.seconds..10.5.seconds, "UntilAcked (the default, ten seconds): took $default")
    }

    /** How long the close of [closer]'s end took, on virtual time, while the other end reads nothing. */
    private fun takes(
        linger: QuicCloseLinger,
        closer: Closer,
        how: How,
    ): Duration {
        var took = Duration.ZERO
        VirtualPair.with(OPTIONS.withCloseLinger(linger)) { pair ->
            val serverSide = pair.accept()
            val mine: CoreQuicConnection =
                when (closer) {
                    Closer.Client -> pair.client.connection.public()
                    Closer.Server -> serverSide.public()
                }
            val mineCore = if (closer == Closer.Client) pair.client.connection else serverSide
            // The peer is gone: nothing reaches it, so nothing is ever acknowledged.
            pair.link.both { drop(probability = 1.0) }
            val written = CompletableDeferred<Unit>()
            val block = endTheBlock(mine, how, written)
            pair.runUntil { written.isCompleted }
            pair.runFor(300.milliseconds)
            val start = pair.now()
            block()
            pair.runUntil(within = 30.seconds) { mineCore.end() is EdgeEnd.Ended }
            took = (pair.now() - start).toDuration()
        }
        return took
    }

    /** As [takes] for a close the test asks by [end], after a write on a plain stream that the gone peer never acknowledges. */
    private fun takesWith(
        linger: QuicCloseLinger,
        closer: Closer,
        end: suspend (CoreQuicConnection) -> Unit,
    ): Duration {
        var took = Duration.ZERO
        VirtualPair.with(OPTIONS.withCloseLinger(linger)) { pair ->
            val serverSide = pair.accept()
            val mine = if (closer == Closer.Client) pair.client.connection.public() else serverSide.public()
            val mineCore = if (closer == Closer.Client) pair.client.connection else serverSide
            pair.link.both { drop(probability = 1.0) }
            val written = CompletableDeferred<Unit>()
            launch {
                val (send, _) = mine.open().getOrElse { error("no stream: $it") }
                send.write(bytes(WRITTEN), SendEnd.More).fold({ }, { error("not written: $it") })
                written.complete(Unit)
            }
            pair.runUntil { written.isCompleted }
            pair.runFor(300.milliseconds)
            val start = pair.now()
            launch { end(mine) }
            pair.runUntil(within = 30.seconds) { mineCore.end() is EdgeEnd.Ended }
            took = (pair.now() - start).toDuration()
        }
        return took
    }

    /**
     * Starts the block that writes to the gone peer and tells [written] once it did; what comes back ends the block the way [how] says. A block that
     * returns or is cancelled holds a stream of the block form, whose bytes are never acknowledged.
     */
    private fun CoroutineScope.endTheBlock(
        connection: CoreQuicConnection,
        how: How,
        written: CompletableDeferred<Unit>,
    ): suspend () -> Unit =
        when (how) {
            How.Returned -> {
                val go = CompletableDeferred<Unit>()
                launch {
                    connection.asBlock { c ->
                        c.openStream { write { repeat(WRITTEN) { writeByte(1) } }.let { } }
                        written.complete(Unit)
                        go.await()
                    }
                }
                suspend { go.complete(Unit) }
            }
            How.Cancelled -> {
                val job =
                    launch {
                        connection.asBlock { c ->
                            c.openStream {
                                write { repeat(WRITTEN) { writeByte(1) } }.let { }
                                written.complete(Unit)
                                awaitCancellation()
                            }
                        }
                    }
                suspend { job.cancel() }
            }
            How.ClosedAs -> {
                launch {
                    val (send, _) = connection.open().getOrElse { error("no stream: $it") }
                    send.write(bytes(WRITTEN), SendEnd.More).fold({ }, { error("not written: $it") })
                    written.complete(Unit)
                }
                suspend {
                    launch { connection.closeAtBlockEnd(UnfinishedWhy.Immediate).let { } }
                    Unit
                }
            }
        }

    private fun Long.toDuration(): Duration = Duration.parse("${this}ns")

    private companion object {
        const val WINDOW = 65_536
        const val WRITTEN = 2_000
        val OPTIONS =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(CertificateCheck.Skipped)
                .withFlowControl(
                    FlowControl.Default
                        .withInitialMaxStreamDataBidiLocal(WINDOW.bytes)
                        .withInitialMaxStreamDataBidiRemote(WINDOW.bytes),
                )

        fun bytes(size: Int) =
            BufferFactory.deterministic().allocate(size.bytes).apply {
                repeat(size) { writeByte(it.toByte()) }
                resetForRead()
            }
    }
}
