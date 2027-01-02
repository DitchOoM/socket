package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.LinkClass
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.loop.Loop
import com.ditchoom.quic.quiche.core.loop.LoopLife
import com.ditchoom.quic.quiche.core.testing.peerKeyOf
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.put
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.Besides
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.replay.conditions.LOCALHOST
import com.ditchoom.quic.quiche.replay.conditions.ReplayClient
import com.ditchoom.quic.quiche.replay.conditions.replayClient
import com.ditchoom.quic.quiche.replay.conditions.replayServer
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * A second QUIC client and server on a [VirtualPair]'s clock and thread, whose datagrams the test carries: QUIC inside something that the
 * outer pair transports, such as a UDP tunnel. What an end sends is handed to the test at once; what the test brings with [toClient] and
 * [toServer] is read at the end's next pass, a millisecond of the pair's time later at most.
 */
internal class CarriedPair private constructor(
    private val pair: VirtualPair,
    private val server: CoreServer,
    private val replayed: ReplayClient,
    private val clientIo: CarriedIo,
    private val serverIo: CarriedIo,
) {
    /** The client's connection, once established. */
    suspend fun client(): QuicConnection = replayed.connection.public()

    fun toClient(datagram: ByteArray) = clientIo.arrive(datagram)

    fun toServer(datagram: ByteArray) = serverIo.arrive(datagram)

    suspend fun accept(): QuicConnection = server.accept().public()

    /** Runs both pairs until [done], which must hold within [within] of virtual time. */
    suspend fun runUntil(
        within: Duration,
        done: () -> Boolean,
    ) {
        val limit = pair.now() + within.inWholeNanoseconds
        while (!done()) {
            check(pair.now() < limit) { "not done within $within of virtual time" }
            pass(replayed.loop)
            pass(server.loop)
            pair.runFor(1.milliseconds)
        }
    }

    private fun pass(loop: Loop) {
        if (loop.life.load() is LoopLife.Stopped) return
        loop.port.beginSleep(loop.pass(pair.clock.at))
        loop.port.endSleep()
    }

    fun close() {
        replayed.connection.abandon(QuicError.NoError)
        replayed.loop.close(Runnable { replayed.handlers.stop() })
        replayed.loop.run()
        server.loop.close(Runnable { server.handlers.stop() })
        server.loop.run()
        replayed.scope.cancel()
    }

    companion object {
        private const val SEED = 77L

        /** Both ends with [options]; the client's handshake starts at once. */
        suspend fun open(
            pair: VirtualPair,
            options: QuicClientOptions,
            fromClient: (ByteArray) -> Unit,
            fromServer: (ByteArray) -> Unit,
        ): CarriedPair {
            // No clock pin bound to it: quiche stays on the clock the outer pair drives.
            val api = object : QuicheApi by platformQuicheApi() {}
            val serverIo = CarriedIo(fromServer)
            val clientIo = CarriedIo(fromClient)
            val server =
                replayServer(api, options.forServer(), leakedMemory(), serverIo, pair.clock, config = ServerConfig(clocks = pair.clocks()))
            clientIo.from = peerKeyOf(LOCALHOST, server.port)
            val client =
                replayClient(
                    api,
                    pair.isolated(options),
                    leakedMemory(),
                    clientIo,
                    pair.clock,
                    pair.clocks(),
                    server.port,
                    SEED,
                    LinkClass.Ethernet,
                )
            serverIo.from = client.local
            client.parts.start()
            return CarriedPair(pair, server, client, clientIo, serverIo)
        }
    }
}

/** An end's socket: what it sends goes to [carry], and what [arrive]s came from [from]. */
private class CarriedIo(
    private val carry: (ByteArray) -> Unit,
) : EndpointLinks {
    private val waiting = ArrayDeque<ByteArray>()

    /** The other end's address, known once that end is made. */
    lateinit var from: PeerKey

    fun arrive(datagram: ByteArray) {
        waiting += datagram
    }

    override fun sendBesides(batch: SendBatch): Besides = Besides.OneSocket

    override fun send(batch: SendBatch): BatchSent {
        for (n in 0 until batch.pending) carry(batch.storage.toByteArray(batch.offsetOf(n), batch.lengthOf(n)))
        return BatchSent.All
    }

    override fun receive(
        ticket: SocketTicket,
        into: ReceiveBatch,
    ): ReceiveResult {
        var got = 0
        while (waiting.isNotEmpty() && got < into.capacity) into.put(got++, waiting.removeFirst(), from)
        return if (got == 0) ReceiveResult.Empty else ReceiveResult.Got(got)
    }

    override fun probe(): SocketProbe = SocketProbe.Open

    override fun close(): SocketClosed = SocketClosed
}
