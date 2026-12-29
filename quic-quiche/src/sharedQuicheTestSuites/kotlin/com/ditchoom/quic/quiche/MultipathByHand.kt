package com.ditchoom.quic.quiche

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds

/** One open path as [QuicheApi.connPaths] tells it. */
internal data class PathRow(
    val id: Int,
    val proven: Boolean,
    val carries: Boolean,
    val silent: Boolean,
    val backup: Boolean,
    val roundTripNanos: Long,
    val largest: Int,
)

/** The multipath calls of a [QuichePairByHand], each made through the binding under test. */
internal class MultipathByHand(
    private val api: QuicheApi,
    val pair: QuichePairByHand,
) {
    private val factory = leakedMemory()
    private val random = Random(SEED)

    /** The memory [paths] reads the open paths through. */
    val rows = (NativeBytes.of(factory.allocate(ROOM.bytes)) as Addressed.Native).bytes

    /** What the last call that wrote [rows] told. */
    val read get() = PathRows(rows)

    /** A connection id and a reset token of the test's own, to be given to quiche as often as it likes. */
    inner class Id {
        private val scid = testScid(factory, random)
        private val tokens = List(2) { testScid(factory, random) }

        /** Gives [conn]'s peer this id for [path], with the first or the second of its tokens. */
        fun give(
            conn: QuicheConn,
            path: Int,
            token: Int = 0,
        ): QuicheNumber =
            pair.onClock(conn) {
                api.connNewScidOnPath(conn, MultipathId(path), scid.address(), QUIC_ISSUED_CONN_ID_LEN, tokens[token].address())
            }

        fun free() {
            scid.freeNativeMemory()
            tokens.forEach { it.freeNativeMemory() }
        }
    }

    private fun PlatformBuffer.address(): Long = nativeMemoryAccess!!.nativeAddress.toLong()

    /** Each end gives the other one id for each of [paths], and one spare for the paths that move. */
    fun giveIds(vararg paths: Int) {
        for (conn in listOf(pair.client, pair.server)) {
            for (path in paths) {
                repeat(2) {
                    val id = Id()
                    id.give(conn, path).fold({ }, { error("an id for path $path was refused with $it") })
                    id.free()
                }
            }
        }
        go()
    }

    /** Opens a path from the client's [endpoint]; quiche's answer. */
    fun open(
        endpoint: Int,
        initialRttNanos: Long = 0L,
    ): PathOpening =
        pair.between(endpoint) { local, localLen, peer, peerLen ->
            api.connOpenPath(pair.client, local, localLen, peer, peerLen, initialRttNanos)
        }

    /** The open paths of [conn], in the order of their ids. */
    fun paths(conn: QuicheConn): List<PathRow> {
        val open = pair.onClock(conn) { api.connPaths(conn, rows.address, MOST) }
        return (0 until open).map { row(it) }.sortedBy { it.id }
    }

    /** How many paths [conn] has open, asked with room for [room] of them only; the room behind is not written. */
    fun openPaths(
        conn: QuicheConn,
        room: Int,
    ): Int {
        for (i in 0 until ROOM / WORD) rows.putLong(i * WORD, UNTOUCHED)
        val open = pair.onClock(conn) { api.connPaths(conn, rows.address, room) }
        for (i in room * PATH_ROW_BYTES / WORD until ROOM / WORD) {
            check(rows.longAt(i * WORD) == UNTOUCHED) { "word $i was written, with room for $room paths" }
        }
        return open
    }

    private fun row(at: Int): PathRow {
        val flags = read.flags(at)
        return PathRow(
            read.id(at).value,
            flags.proven,
            flags.carries,
            flags.silent,
            flags.backup,
            read.roundTripNanos(at),
            read.largestDatagram(at),
        )
    }

    fun move(
        path: Int,
        endpoint: Int,
    ): QuicheNumber =
        pair.between(endpoint) { local, localLen, peer, peerLen ->
            api.connMovePath(pair.client, MultipathId(path), local, localLen, peer, peerLen)
        }

    /** What [block] answers on the clock of [conn]. */
    inline fun <T> on(
        conn: QuicheConn,
        block: QuicheApi.() -> T,
    ): T = pair.onClock(conn) { api.block() }

    /** Everything both ends have to say arrives. */
    fun go() = pair.exchange(ONE_WAY) { true }

    /** At which of the client's endpoints the next packets of [stream] with data that [from] sends leave or arrive. */
    fun leavesFrom(
        stream: QuicStreamId,
        from: QuicheConn = pair.client,
    ): Set<Int> {
        check(pair.streamSend(from, stream, "d".repeat(DATA), fin = false) == DATA)
        val sent = pair.sends(from)
        pair.deliver(sent, if (from == pair.client) pair.server else pair.client)
        go()
        return sent.filter { it.bytes.size > DATA }.map { it.clientEndpoint }.toSet()
    }

    fun close() {
        rows.free()
        pair.close()
    }

    companion object {
        val ONE_WAY = 30.milliseconds
        private const val SEED = 0x4D50L
        private const val MOST = 8
        private const val WORD = 8
        private const val ROOM = MOST * PATH_ROW_BYTES
        private const val UNTOUCHED = 0x5A5A_5A5A_5A5A_5A5AL
        private const val DATA = 600

        /** A pair whose ends allow path ids up to [client] and [server]. */
        suspend fun open(
            env: MigrationSimEnv,
            client: Int = 3,
            server: Int = 3,
        ): MultipathByHand {
            val api = env.api
            val pair =
                QuichePairByHand.open(
                    env,
                    configureClient = { check(api.configOfferMultipath(it, MultipathId(client)) == 0) },
                    configureServer = { check(api.configOfferMultipath(it, MultipathId(server)) == 0) },
                )
            return MultipathByHand(api, pair).also { it.go() }
        }
    }
}
