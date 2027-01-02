package com.ditchoom.tcp.testkit.contract

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.buffer.use
import com.ditchoom.io.ByteLink
import com.ditchoom.io.LentWrites
import com.ditchoom.io.LetGo
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.read
import com.ditchoom.io.testkit.ByteLinkContract
import com.ditchoom.io.testkit.ByteLinkRig
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.io.writeAll
import com.ditchoom.outcome.End
import com.ditchoom.tcp.TcpConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** How an engine makes the [ByteLink] over one end of a TCP connection. */
fun interface TcpLinks {
    /** The link that reads and writes [connection]. */
    fun linkOf(connection: TcpConnection): ByteLink
}

/**
 * A socket's link is held to the rules every [ByteLink] keeps (see [ByteLinkContract]: one report per read and write, bytes in order
 * whatever the room, the finish said again after it, our direction ending with reads still working, a harmless close), on every
 * platform that has sockets. The link under test is [links] over the pair's client end; the peer is the pair's accepted end, read
 * and written through a link of the same engine.
 *
 * An engine subclasses it once with a factory of connected pairs and its link maker. The factory disposes what it made after
 * each test (the suite closes the client link; the accepted end belongs to the factory).
 */
abstract class TcpByteLinkContract(
    private val pairs: ContractFactory<TcpPair>,
    private val links: TcpLinks,
) : ByteLinkContract() {
    override suspend fun disposed() = pairs.dispose()

    override suspend fun rig(inbound: List<String>): ByteLinkRig = rig(inbound, CompletableDeferred(Unit))

    override suspend fun lateRig(): ByteLinkRig = rig(emptyList(), CompletableDeferred())

    /** Every engine of ours goes on from a copy. */
    override fun mayAnswer(said: LetGo): Boolean = said == LetGo.Now

    private suspend fun rig(
        inbound: List<String>,
        reads: CompletableDeferred<Unit>,
    ): ByteLinkRig {
        // Off the test dispatcher: runTest skips its delays, and a connect's own deadline would pass at once.
        val runsOn = elsewhere()
        val pair = withContext(runsOn) { pairs.create() }
        val peerScope = CoroutineScope(SupervisorJob() + runsOn)
        // Awaited by [ByteLinkRig.peerReceived], which so sees a failure of the peer, and its cancellation at the close.
        val peerHeard =
            peerScope.async {
                val peer = links.linkOf(pair.accepted)
                for (chunk in inbound) peer.writeAll(listOf(chunk.toReadBuffer()), IgnoreWrites)
                peer.finish(IgnoreWrites)
                reads.await()
                readUntilFinished(peer)
            }
        val client = links.linkOf(pair.client)
        val link =
            object : ByteLink by client {
                override suspend fun read(
                    into: WriteBuffer,
                    to: LinkReads,
                ) {
                    // Off the test dispatcher, as the connect: runTest skips delays, and a read's deadline would pass at once.
                    withContext(runsOn) { client.read(into, to) }
                }

                override suspend fun close() {
                    client.close()
                    peerScope.cancel()
                }
            }
        return object : ByteLinkRig {
            override val link: ByteLink = link

            // The peer has everything we wrote once it saw our direction end; ending it twice is harmless on every platform.
            override suspend fun peerReceived(): String {
                client.finish(IgnoreWrites)
                return peerHeard.await()
            }

            override fun peerReads() = reads.complete(Unit).let { }
        }
    }

    /** The copies a write that nobody wants back may make: none. A link in memory, which copies all it is given, says otherwise. */
    protected open val copiesAllowed: Int = 0

    @Test
    fun aWriteThatNobodyWantsBackIsNotCopied() =
        runTcpContract(pairs) {
            val rig = rig(emptyList())
            val copies = CopiesMade()
            val told = ToldWrites()
            withContext(elsewhere()) {
                val writes = LentWrites(rig.link, copies)
                BufferFactory.Default.allocate(PIECE).use { piece ->
                    // The peer reads it as text, and new memory holds anything where it is not the JVM's.
                    piece.fill('a'.code.toByte())
                    piece.resetForRead()
                    repeat(ROUNDS) { writes.writeAll(List(PIECES) { piece.slice(0, piece.limit(), piece.byteOrder) }, told.next()) }
                }
            }
            assertEquals(ROUNDS * PIECES * PIECE.inWholeBytes.toInt(), rig.peerReceived().length)
            assertTrue(copies.made <= copiesAllowed, "${copies.made} copies of what nobody wanted back")
            rig.link.close()
        }

    private class CopiesMade : BufferFactory by BufferFactory.Default {
        var made = 0
            private set

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            made++
            return BufferFactory.Default.allocate(size, byteOrder)
        }
    }

    /** The peer resets with a machine's gathered write part way: the pump is told that once, and never that the bytes went. */
    @Test
    fun aPeersResetUnderAGatheredWriteIsToldAndNeverAsWritten() =
        runTcpContract(pairs) {
            val pair = pairs.create()
            val client = links.linkOf(pair.client)
            val told = ToldWrites()
            val writing =
                async(start = CoroutineStart.UNDISPATCHED) {
                    // More than both kernels hold, in buffers of which many share a portion.
                    BufferFactory.Default.allocate(PIECE).use { piece ->
                        piece.position(piece.limit())
                        piece.resetForRead()
                        while (told.said.isEmpty()) {
                            client.writeAll(List(PIECES) { piece.slice(0, piece.limit(), piece.byteOrder) }, told.next())
                        }
                    }
                }
            pair.accepted.read { skip() }.mustSucceed()
            pair.accepted.abort()
            writing.await()
            val end = told.said.single()
            assertTrue(mayTellPeerResetAs(end), "the write ended with $end")
        }

    /**
     * How a write that met the peer's reset may be told. Only a reset; but a host whose system answers a send after the reset has
     * arrived with a different error than the one of the reset itself (Windows: `WSAECONNABORTED`, "aborted by the software in your
     * host machine", for a send that follows the peer's `WSAECONNRESET`) says what the system said.
     */
    protected open fun mayTellPeerResetAs(end: End): Boolean = end is End.PeerReset

    /** Each write told: a portion that went is forgotten, one that ended the link is kept. */
    private class ToldWrites : LinkWrites {
        val said = ArrayList<End>()
        private var open = false

        fun next(): LinkWrites = apply { open = true }

        override fun written() = told()

        override fun ended(end: End) {
            told()
            said += end
        }

        private fun told() {
            assertTrue(open, "one write told twice")
            open = false
        }
    }

    private suspend fun readUntilFinished(link: ByteLink): String {
        val text = StringBuilder()
        val into = BufferFactory.Default.allocate(READ)
        try {
            while (true) {
                into.resetForWrite()
                val reads = Told()
                link.read(into, reads)
                when (val said = reads.end) {
                    is Told.Said.Bytes -> {
                        into.resetForRead()
                        text.append(into.readText(said.count))
                    }
                    Told.Said.Finished, is Told.Said.Ended -> return text.toString()
                }
            }
        } finally {
            into.freeIfNeeded()
        }
    }

    private companion object {
        val PIECE = 4.KiB

        /** Rounds of [PIECES]: more than a loopback connection holds. */
        const val ROUNDS = 100
        val READ = 16.KiB
        const val PIECES = 64
    }

    private object IgnoreWrites : LinkWrites {
        override fun written() = Unit

        override fun ended(end: End) = Unit
    }

    /** What a read told: exactly one of the three. */
    private class Told : LinkReads {
        sealed interface Said {
            class Bytes(
                val count: Int,
            ) : Said

            data object Finished : Said

            class Ended(
                val end: End,
            ) : Said
        }

        var end: Said = Said.Bytes(0)
            private set

        override fun bytes(count: Int) {
            end = Said.Bytes(count)
        }

        override fun finished() {
            end = Said.Finished
        }

        override fun ended(end: End) {
            this.end = Said.Ended(end)
        }
    }
}
