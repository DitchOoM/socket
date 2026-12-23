@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.readText
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.conscrypt.Conscrypt
import java.security.Provider
import javax.net.ssl.SSLContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

/**
 * Reads after our own direction ended (`closeWrite`: a request said whole, then its answer read). Whatever the peer sends that
 * carries no application bytes (its session tickets, a KeyUpdate) is not its end: the read goes on to what comes after, and the
 * clean end is only the peer's close_notify. Real engines: the JDK's, and Conscrypt, which answers CLOSED to every unwrap from our
 * close_notify on.
 */
class TlsReadsAfterCloseWriteTests {
    private enum class Halves { BothOpen, OursEnded }

    private enum class Arrives { Together, TicketsFirst }

    /** What each read gave, "|" where the peer's end was read as clean, and the failure that ended it if one did. */
    private fun Open.reads(count: Int): List<String> =
        runBlocking {
            List(count) {
                try {
                    val read = records.unwrap(Duration.INFINITE)
                    val text = if (read.remaining() == 0) CLEAN_END else read.readText(read.remaining())
                    records.giveBack(read)
                    text
                } catch (e: TransportException) {
                    e.failure.toString()
                }
            }
        }

    /** A client connection whose tickets the peer has sent and the client has not read, with [Open.peer]'s wire bytes of them. */
    private fun ticketsUnread(provider: Provider?): Pair<Open, ByteArray> {
        val context = if (provider != null) SSLContext.getInstance("TLS", provider) else SSLContext.getInstance("TLS")
        val client = context.apply { init(null, arrayOf(TrustAll), null) }.createSSLEngine("localhost", 443)
        val server = testServerTlsContext().createSSLEngine()
        client.useClientMode = true
        server.useClientMode = false
        client.enabledProtocols = arrayOf("TLSv1.3")
        val tickets = handshakeKeepingTickets(client, server)
        check(tickets.isNotEmpty()) { "the server sent no ticket: this test needs one" }
        return Open(client, server) to tickets
    }

    @Test
    fun theServersTicketsBeforeItsResponseAreNotItsEnd() {
        for (provider in listOf(Conscrypt.newProvider(), null)) {
            for (halves in Halves.entries) {
                for (arrives in Arrives.entries) {
                    for (said in listOf(true, false)) {
                        val (open, tickets) = ticketsUnread(provider)
                        open.write("request")
                        if (halves == Halves.OursEnded) runBlocking { open.records.sendCloseNotify(Duration.INFINITE) }
                        var response = seal(open.peer, "response")
                        if (said) {
                            open.peer.closeOutbound()
                            response += seal(open.peer, "")
                        }
                        when (arrives) {
                            Arrives.Together -> open.arrive(tickets + response, Int.MAX_VALUE)
                            Arrives.TicketsFirst -> {
                                open.arrive(tickets, Int.MAX_VALUE)
                                open.later = CompletableDeferred(response)
                            }
                        }
                        val end = if (said) CLEAN_END else TransportFailure.Closed.EndUnconfirmed.toString()
                        assertEquals(
                            listOf("response", end, end),
                            open.reads(3),
                            "${provider?.name ?: "JDK"}, $halves, $arrives, the server says its end: $said",
                        )
                    }
                }
            }
        }
    }

    @Test
    fun aKeyUpdateAfterOurCloseNotifyIsNotThePeersEnd() {
        for (side in Side.entries) {
            for (provider in if (side == Side.Client) listOf(null, Conscrypt.newProvider()) else listOf(null)) {
                for (chunk in listOf(1, Int.MAX_VALUE)) {
                    val open = open(side, "TLSv1.3", provider)
                    runBlocking { open.records.sendCloseNotify(Duration.INFINITE) }
                    open.arrive(
                        seal(open.peer, "start.") + open.peer.beginAgain() + seal(open.peer, "d0.") + seal(open.peer, "d1."),
                        chunk,
                    )
                    val (text, failure) = open.readToTheEnd()
                    val where = "$side ${provider?.name ?: "JDK"}, $chunk at a time"
                    assertEquals("start.d0.d1.", text, where)
                    assertEquals<TransportFailure>(TransportFailure.Closed.EndUnconfirmed, failure, where)
                }
            }
        }
    }

    private companion object {
        const val CLEAN_END = "|"
    }
}
