@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: a client's native path ends are kept here.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.udp.EncodedSockAddr

/**
 * What quiche's calls need of a path's local [end]: the receive info for datagrams that arrive on it, and the loop's socket that datagrams
 * quiche writes from there leave by ([out]). [made] says whose its sockaddr and receive info are, and so who frees them.
 */
internal class LocalAddr(
    val end: PathEnd,
    val recvInfo: QuicheRecvInfo,
    val made: Made,
    target: SendTarget,
) {
    val info = RecvFrom(recvInfo)
    val out = Outgoing.To(target, end.socket)

    /** How the connection's datagrams are sent while this is its one endpoint. */
    val fixed = Sorting.Fixed(out)
}

/** Who made a [LocalAddr]'s sockaddr and receive info. */
internal sealed interface Made {
    /** The connect's own, freed with the path the connection was opened on. */
    data object ByEdge : Made

    class Here(
        val sockAddr: EncodedSockAddr,
    ) : Made
}

/** The end a client left last: kept while a datagram that crossed the move may still come for it. */
private sealed interface Previous {
    data object None : Previous

    class Held(
        val local: LocalAddr,
    ) : Previous
}

/** The local ends a client's paths leave from, three at most: the carrying one, the one of an open move, and the one left last. */
@Confined
internal class PathEnds(
    val first: LocalAddr,
    private val free: (QuicheRecvInfo, Made) -> Unit,
) {
    private val all = ArrayList<LocalAddr>(1).also { it += first }
    private var previous: Previous = Previous.None

    fun take(local: LocalAddr) {
        all += local
    }

    fun of(end: PathEnd): LocalAddr = readAt(end.socket, end)

    /** The end on the socket [on], else [otherwise]'s: a socket whose end is gone, or not taken yet, is read as that. Asked for each datagram. */
    fun readAt(
        on: SocketTicket,
        otherwise: PathEnd,
    ): LocalAddr {
        for (i in all.indices) if (all[i].end.socket == on) return all[i]
        return all.first { it.end === otherwise }
    }

    /** [end] is left behind: it is kept as the previous one, and the one kept before it is freed. */
    fun leave(end: PathEnd) {
        val left = of(end)
        when (val was = previous) {
            is Previous.None -> Unit
            is Previous.Held -> {
                all.remove(was.local)
                free(was.local.recvInfo, was.local.made)
            }
        }
        previous = Previous.Held(left)
    }

    fun each(each: (LocalAddr) -> Unit) = all.forEach(each)
}
