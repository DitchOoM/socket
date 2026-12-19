@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.ByteLink
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.testkit.ByteLinkContract
import com.ditchoom.io.testkit.ByteLinkRig
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TcpConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.test.fail

/**
 * A socket's link is held to the rules every [ByteLink] keeps, on every platform that has sockets: the same suite the file link
 * and the in-memory link pass. The peer is this library's own server on loopback, speaking through the same link type.
 */
class TcpByteLinkContractTests : ByteLinkContract() {
    override suspend fun rig(inbound: List<String>): ByteLinkRig {
        val listener = TcpListener.bindLoopback(0).orReturn { fail("not bound: $it") }
        val peerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val peerHeard = CompletableDeferred<String>()
        peerScope.launch {
            listener.serve {
                val peer = ByteStreamLink(this)
                for (chunk in inbound) peer.write(listOf(chunk.toReadBuffer()), IgnoreWrites)
                peer.finish(IgnoreWrites)
                peerHeard.complete(readUntilFinished(peer))
            }
        }
        // Off the test dispatcher: runTest skips its delays, and a connect's own deadline would pass at once.
        val connection =
            withContext(
                Dispatchers.Default,
            ) { TcpConnection.connect(Dial("127.0.0.1", listener.port)) }.orReturn { fail("not connected: $it") }
        val client = ByteStreamLink(connection)
        val link =
            object : ByteLink by client {
                override suspend fun read(
                    into: com.ditchoom.buffer.WriteBuffer,
                    to: LinkReads,
                ) {
                    // Off the test dispatcher, as the connect: runTest skips delays, and a read's deadline would pass at once.
                    withContext(Dispatchers.Default) { client.read(into, to) }
                }

                override suspend fun close() {
                    client.close()
                    listener.stopAccepting()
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
            if (reads.finished || reads.ended != null) return text.toString()
            into.resetForRead()
            text.append(into.readText(reads.count))
        }
    }

    private object IgnoreWrites : LinkWrites {
        override fun written() = Unit

        override fun ended(end: End) = Unit
    }

    private class Told : LinkReads {
        var count = 0
        var finished = false
        var ended: End? = null

        override fun bytes(count: Int) {
            this.count = count
        }

        override fun finished() {
            finished = true
        }

        override fun ended(end: End) {
            ended = end
        }
    }
}
