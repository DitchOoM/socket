package com.ditchoom.tcp.testkit.contract

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.ByteLink
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.testkit.ByteLinkContract
import com.ditchoom.io.testkit.ByteLinkRig
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.io.writeAll
import com.ditchoom.outcome.End
import com.ditchoom.tcp.TcpConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext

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

    override suspend fun rig(inbound: List<String>): ByteLinkRig {
        // Off the test dispatcher: runTest skips its delays, and a connect's own deadline would pass at once.
        val pair = withContext(Dispatchers.Default) { pairs.create() }
        val peerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        // Awaited by [ByteLinkRig.peerReceived], which so sees a failure of the peer, and its cancellation at the close.
        val peerHeard =
            peerScope.async {
                val peer = links.linkOf(pair.accepted)
                for (chunk in inbound) peer.writeAll(listOf(chunk.toReadBuffer()), IgnoreWrites)
                peer.finish(IgnoreWrites)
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
                    withContext(Dispatchers.Default) { client.read(into, to) }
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
        }
    }

    private suspend fun readUntilFinished(link: ByteLink): String {
        val text = StringBuilder()
        while (true) {
            val into = BufferFactory.Default.allocate(64.bytes)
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
