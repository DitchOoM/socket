package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.quiche.replay.conditions.REPLAY_DEADLINE
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A client whose address changes to one that nothing sent to reaches: a translator that begins in the middle of a session and does not
 * know the way back. The server validates the address (RFC 9000 section 8.2), sends it at most three times what came from it (section
 * 8.1), and goes back to the address it knew when that fails (section 9.3.2). The server keeps to the
 * limit and goes on serving the client.
 */
class ChangedAddressVirtualTests {
    @Test
    fun aClientThatMovesOnFromAnAddressNothingReachesIsServedOnItsNewSocket() =
        changedAddress(Client.OpensAnotherSocket) { pair, echoes ->
            pair.translateOneWay(pair.falseAddress())
            pair.runUntil(20.seconds) { pair.promotedAt > 0 }
            pair.runFor(2.seconds)
            val got = echoes.during(pair, 10.seconds)
            assertTrue(got >= AT_REST, "echoes in 10 s on the client's new socket: $got")
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
            pair.assertNeverPastThreeTimes(pair.falseAddress())
        }

    @Test
    fun aClientThatStaysIsStillAnsweredWhereTheServerKnewIt() =
        changedAddress(Client.Stays) { pair, echoes ->
            pair.translateOneWay(pair.falseAddress())
            // Each time the new address fails its validation the server answers at the one it knew, and follows the client away again.
            val got = echoes.during(pair, 45.seconds)
            assertTrue(got >= 5, "echoes in 45 s: $got")
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
            pair.assertNeverPastThreeTimes(pair.falseAddress())
        }

    /** Several address changes in a short time. */
    @Test
    fun aClientSeenFromManyAddressesInAShortTimeIsServedOnTheLast() =
        changedAddress(Client.Stays) { pair, echoes ->
            val real = pair.clientAddress()
            val last = real.copy(port = real.port + 7)
            val sentBefore = pair.sentBy(End.Client).size
            val passing = List(PASSING) { pair.falseAddress(it) }
            pair.unbound += passing
            pair.unbound += real
            pair.natSees = {
                val n = pair.sentBy(End.Client).size - sentBefore
                if (n < PASSING) passing[n] else last
            }
            val done = echoes.done
            pair.runUntil(2.seconds) { echoes.done > done }
            val got = echoes.during(pair, 10.seconds)
            assertTrue(got >= AT_REST, "echoes in 10 s on the last address: $got")
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
        }
}

/** One stream that echoes a byte every [EVERY], each held until the last was answered. */
private const val PASSING = 8

/** The echoes of 10 s on a path at rest, less two. */
private const val AT_REST = 60

internal class HeldEchoes {
    var done = 0
        private set

    suspend fun during(
        pair: VirtualPair,
        length: Duration,
    ): Int {
        val before = done
        pair.runFor(length)
        return done - before
    }

    fun over(
        scope: CoroutineScope,
        pair: VirtualPair,
        server: CoreConnection,
    ): List<Job> =
        listOf(
            scope.launch {
                // swallowed-cause-ok: the echo ends with its connection, and each test reads how that stands
                runCatching {
                    val stream = server.acceptStream()
                    while (true) stream.read(REPLAY_DEADLINE) { stream.writeFullyFreeing(copyOf(it), REPLAY_DEADLINE) }
                }
            },
            scope.launch {
                // swallowed-cause-ok: the echo ends with its connection, and each test reads how that stands
                runCatching {
                    val stream = pair.client.connection.openStream()
                    while (true) {
                        stream.writeFullyFreeing(oneByte(), REPLAY_DEADLINE)
                        stream.read(REPLAY_DEADLINE) { it.readByte() }
                        done++
                        pair.feedTimer.until(pair.feedTimer.now() + EVERY.inWholeNanoseconds)
                    }
                }
            },
        )

    private fun oneByte(): ReadBuffer {
        val out = BufferPool.io.allocate(1.bytes)
        out.writeByte(1)
        out.resetForRead()
        return out
    }

    private fun copyOf(from: ReadBuffer): ReadBuffer {
        val out = BufferPool.io.allocate(from.remaining().bytes)
        while (from.hasRemaining()) out.writeByte(from.readByte())
        out.resetForRead()
        return out
    }

    private companion object {
        val EVERY = 100.milliseconds
    }
}

/** What a client does about a path that went silent. */
internal enum class Client {
    /** It opens a socket on a fresh port, as every connect's does. */
    OpensAnotherSocket,

    /** It stays on the socket it has. */
    Stays,
}

/** An echo that has run for 3 s, and [body] over it. */
internal fun changedAddress(
    client: Client,
    server: ServerConn = ServerConn(),
    options: QuicOptions = STANDBY_OPTIONS,
    body: suspend CoroutineScope.(VirtualPair, HeldEchoes) -> Unit,
) = VirtualPair.with(options, serverApi = { server.over(it) }) { pair ->
    val run = StandbyRun(pair, ScriptedStandby())
    when (client) {
        Client.OpensAnotherSocket -> run.start(this)
        Client.Stays -> Unit
    }
    val echoes = HeldEchoes()
    val jobs = echoes.over(this, pair, pair.accept())
    pair.runFor(3.seconds)
    assertTrue(echoes.done > 10, "the echo runs before anything happens: ${echoes.done}")
    try {
        body(pair, echoes)
    } finally {
        jobs.forEach { it.cancel() }
        run.stop()
    }
}

/** 127.0.0.10 and up: hosts the client never has. */
internal fun VirtualPair.falseAddress(n: Int = 0): PathKey = clientAddress().copy(lo = 0x7F00000AL + n, port = 61_000)

/** At no moment had the server sent [address], which it never validated, more than three times what had come from it (RFC 9000 section 8.1). */
internal fun VirtualPair.assertNeverPastThreeTimes(address: PathKey) {
    val sent = repliedTo.filter { it.address == address }
    assertTrue(sent.isNotEmpty(), "the server never answered $address")
    var total = 0L
    for (hop in sent) {
        total += hop.size
        val came = receivedAtServer.filter { it.address == address && it.at <= hop.at }.sumOf { it.size }
        assertTrue(total <= 3L * came, "sent $total bytes to an address $came bytes had come from, at ${hop.at}")
    }
}
