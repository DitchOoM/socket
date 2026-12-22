package com.ditchoom.quic.quiche.core.path

import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuichePathEventType
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.ReplySource
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.life.PeerAddress
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.testDriverActions
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.udp.SockAddr
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.encodeToNative
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A server connection keeps an address for each path quiche holds and no more: one whose datagram quiche made no path for takes no
 * place, and shares one receive info with the next. An address is let go when quiche lets its path go, never before.
 */
class ServerPathsSprayedAddressesTests {
    /** The receive infos made and freed through it; a connection handle with nothing behind it has no ids left to ask for. */
    private class CountingApi(
        private val real: QuicheApi,
    ) : QuicheApi by real {
        var made = 0
            private set
        val freed = ArrayList<QuicheRecvInfo>()

        /** Those made and not freed; one freed that is not among them is counted in [freedTwice]. */
        private val open = HashSet<QuicheRecvInfo>()
        var freedTwice = 0
            private set

        fun live(): Int = open.size

        override fun recvInfoNew(
            fromAddr: Long,
            fromAddrLen: Int,
            toAddr: Long,
            toAddrLen: Int,
        ): QuicheRecvInfo {
            made++
            return real.recvInfoNew(fromAddr, fromAddrLen, toAddr, toAddrLen).also { open += it }
        }

        override fun recvInfoFree(info: QuicheRecvInfo) {
            freed += info
            if (open.remove(info)) real.recvInfoFree(info) else freedTwice++
        }

        override fun connScidsLeft(conn: QuicheConn): Long = 0L

        /** What quiche holds, by the peer's port; [none] for the rest. */
        val held = HashMap<Int, PathStanding>()
        var none = PathStanding.NoPath

        override fun connPathState(
            conn: QuicheConn,
            localAddr: Long,
            localLen: Int,
            peerAddr: Long,
            peerLen: Int,
        ): Int = (held[real.sockAddrPort(peerAddr)] ?: none).ordinal

        override fun connPathEventNext(
            conn: QuicheConn,
            localOut: Long,
            localLenOut: Long,
            peerOut: Long,
            peerLenOut: Long,
        ): QuichePathEventType? = null

        override fun connRetiredScids(conn: QuicheConn): Int = 0
    }

    private val factory = leakedMemory()
    private val server = PathKey(4, 4433, 0L, LOOPBACK)

    private fun key(port: Int) = PathKey(4, port, 0L, LOOPBACK)

    /** A server connection whose first peer address is [FIRST_PORT], and what it frees. */
    private inline fun withPaths(
        arrival: SocketTicket = SocketTicket.FIRST,
        body: (ServerPaths, CountingApi) -> Unit,
    ) {
        val api = CountingApi(platformQuicheApi())
        val q = QuicheConnRef(api, QuicheConn(1L))
        // What a path's release frees: its receive info, and the sockaddr memory the paths made for an address they followed.
        val release: (QuicheRecvInfo, Made) -> Unit = { info, made ->
            api.recvInfoFree(info)
            when (made) {
                is Made.Here -> made.sockAddr.free()
                is Made.ByEdge -> Unit
            }
        }
        val peer = key(FIRST_PORT).encodeToNative(factory)
        val local = server.encodeToNative(factory)
        val target = SendTarget.ServerReply(key(FIRST_PORT), ReplySource.Recorded(server))
        val first = SinglePath(q, SockAddr(peer.address, peer.length), SockAddr(local.address, local.length), target)
        val paths =
            ServerPaths(
                q,
                first,
                key(FIRST_PORT),
                server,
                arrival,
                factory,
                IdIssuer(factory, testDriverActions()),
                IdsWanted(),
                IdsRetired(),
            ) { info, made -> release(info, made) }
        try {
            body(paths, api)
        } finally {
            paths.made(release)
            api.sendInfoFree(paths.sendInfo)
            peer.free()
            local.free()
        }
        assertEquals(0, api.freedTwice, "receive infos freed twice")
        assertEquals(0, api.live(), "receive infos left once the paths were freed")
    }

    /** A datagram from [port] arrives and quiche reads it. */
    private fun ServerPaths.datagram(port: Int): Followed {
        recvInfo(key(port), SocketTicket.FIRST)
        return fed()
    }

    @Test
    fun anAddressWithoutAPathTakesNoPlace() =
        withPaths { paths, api ->
            api.held[FIRST_PORT] = PathStanding.Validated
            repeat(SPRAYED) { assertEquals(Followed.Yes, paths.datagram(FIRST_PORT + 1 + it)) }
            assertEquals(2, api.live(), "live receive infos: the connection's and the last stranger's")
            paths.step()
            assertEquals(PeerAddress.Validated, paths.address())
            assertIs<Sorting.Fixed>(paths.sorting(), "the connection has one address")

            api.held[MOVED] = PathStanding.Validating
            assertEquals(Followed.Yes, paths.datagram(MOVED))
            assertIs<Sorting.ByAddress>(paths.sorting(), "the address the peer moved to is followed")
            assertEquals(2, api.live(), "live receive infos: one for each path")
        }

    @Test
    fun anAddressIsLetGoWithItsPathAndNeverBefore() =
        withPaths { paths, api ->
            api.held[FIRST_PORT] = PathStanding.Validated
            val moved = (1 until PLACES).map { FIRST_PORT + it }
            for (port in moved) {
                api.held[port] = PathStanding.Validating
                paths.datagram(port)
            }
            api.none = PathStanding.NoRoom
            assertEquals(Followed.NoRoom, paths.datagram(MOVED), "quiche has no room")
            assertEquals(PLACES + 1, api.live(), "live receive infos: one for each path and the stranger's")

            api.held -= moved.first()
            api.held[MOVED] = PathStanding.Validating
            assertEquals(Followed.Yes, paths.datagram(MOVED))
            assertEquals(PLACES, api.live(), "live receive infos: one for each path")
            assertEquals(1, api.freed.size, "one path went, and its receive info with it")
        }

    /** [port]'s path goes between two datagrams, with no other made for it, and the peer is heard from there again. */
    private fun pathGoesAndComesBack(
        port: Int,
        heardLast: Int,
    ) = withPaths { paths, api ->
        api.held[FIRST_PORT] = PathStanding.Validated
        api.held[MOVED] = PathStanding.Validating
        paths.datagram(MOVED)
        paths.datagram(FIRST_PORT)
        paths.datagram(heardLast)
        api.held -= port
        paths.step()

        api.held[port] = PathStanding.Validating
        assertEquals(Followed.Yes, paths.datagram(port))
        paths.step()
        assertEquals(2, api.live(), "live receive infos: one for each path")
        api.held -= port
        paths.step()
    }

    @Test
    fun anAddressWhosePathWentAndCameBackIsHeldOnce() {
        for (port in listOf(FIRST_PORT, MOVED)) {
            for (heardLast in listOf(FIRST_PORT, MOVED)) {
                pathGoesAndComesBack(port, heardLast)
            }
        }
    }

    @Test
    fun aRepeatedDatagramFromAnAddressReusesItsReceiveInfo() =
        withPaths { paths, api ->
            val first = paths.recvInfo(key(MOVED), SocketTicket.FIRST).recvInfo
            paths.fed()
            assertEquals(first, paths.recvInfo(key(MOVED), SocketTicket.FIRST).recvInfo, "without a path")
            api.held[MOVED] = PathStanding.Validating
            paths.fed()
            assertEquals(first, paths.recvInfo(key(MOVED), SocketTicket.FIRST).recvInfo, "with one")
            assertEquals(2, api.made, "receive infos made")
        }

    @Test
    fun theAddressReadsAsThePathLastWrittenToStands() =
        withPaths { paths, api ->
            api.held[FIRST_PORT] = PathStanding.Validated
            api.held[MOVED] = PathStanding.Validating
            paths.datagram(MOVED)
            for (standing in listOf(PathStanding.Validating, PathStanding.Failed, PathStanding.Validated)) {
                api.held[MOVED] = standing
                paths.step()
                paths.writtenTo(FIRST_PORT)
                assertEquals(PeerAddress.Validated, paths.address(), "written to the first address, the other $standing")
                paths.writtenTo(MOVED)
                val expected = if (standing == PathStanding.Validated) PeerAddress.Validated else PeerAddress.Unvalidated
                assertEquals(expected, paths.address(), "written to one that stands $standing")
            }
        }

    /** Quiche wrote a datagram to [port]. */
    private fun ServerPaths.writtenTo(port: Int) {
        val to = key(port).encodeToNative(factory)
        assertIs<Outgoing.To>(outgoing(to.address))
        to.free()
    }

    @Test
    fun theFirstPathsRepliesLeaveByTheSocketItsInitialArrivedOn() {
        val arrival = SocketTicket.of(index = 2, generation = 1)
        withPaths(arrival) { paths, _ ->
            assertEquals(arrival, assertIs<Sorting.Fixed>(paths.sorting()).to.socket)
        }
    }

    private companion object {
        const val FIRST_PORT = 50_000
        const val SPRAYED = 100
        const val PLACES = 8
        const val MOVED = 60_000
        const val LOOPBACK = 0x7F000001L
    }
}
