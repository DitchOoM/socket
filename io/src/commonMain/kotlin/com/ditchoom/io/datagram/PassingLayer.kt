@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos

/**
 * A [DatagramMachine] that carries another one, [upper]: encryption, a relay, a search for a path. **News is passed on, bytes never are.** What
 * is only news of the path ([onReady], [onCut], [onPeerRefused], [onLinkLost]) goes to [upper] unless the layer overrides it, and so does news
 * that is added to [DatagramMachine] later: a layer that was compiled before it passes it on. What carries bytes of the wire ([onDatagram],
 * [onFlush]) has no body here, so no layer can let through by omission what it should have decrypted or checked.
 *
 * - A layer that calls its peers and ends by other names than the network does translates them in one place, [nameAbove], which news added later
 *   uses too.
 * - A layer whose path is not ready when the one below it is (a handshake comes first) overrides [onReady], and tells [upper] itself when it is,
 *   with what it learned added to the [LinkInfo].
 * - A layer that ends for a reason of its own tells it as [DatagramRefusal.LinkRefusal.Layer].
 */
@EngineApi
abstract class PassingLayer(
    protected val upper: DatagramMachine,
) : DatagramMachine {
    /** What [upper] calls [peer] at the end [on], by the names of the layer below; asked for each news. [peer] is [PeerKey.Unknown] in news of an end as a whole. */
    protected open fun nameAbove(
        peer: PeerKey,
        on: PeerKey,
    ): NameAbove = NameAbove.Same

    /** Calls [tell] with the names [upper] has, or not at all. */
    private inline fun passOn(
        peer: PeerKey,
        on: PeerKey,
        tell: (peer: PeerKey, on: PeerKey) -> Unit,
    ) = when (val name = nameAbove(peer, on)) {
        NameAbove.Same -> tell(peer, on)
        is NameAbove.As -> tell(name.peer, name.on)
        NameAbove.Unheard -> Unit
    }

    override fun onReady(
        peer: PeerKey,
        on: PeerKey,
        info: LinkInfo,
        now: Nanos,
    ): Unit = passOn(peer, on) { p, o -> upper.onReady(p, o, info, now) }

    override fun onCut(
        from: PeerKey,
        on: PeerKey,
        now: Nanos,
    ): Unit = passOn(from, on) { p, o -> upper.onCut(p, o, now) }

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ): Unit = passOn(peer, on) { p, o -> upper.onPeerRefused(p, o, why, now) }

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ): Unit = passOn(PeerKey.Unknown, on) { _, o -> upper.onLinkLost(o, why, now) }
}

/** What the machine above a [PassingLayer] calls a peer and an end of the layer below. Closed. */
@EngineApi
sealed interface NameAbove {
    /** The same names. */
    data object Same : NameAbove

    /** [peer] and [on]. */
    class As(
        val peer: PeerKey,
        val on: PeerKey,
    ) : NameAbove

    /** Nothing: the machine above knows nothing of it, and does not hear the news. */
    data object Unheard : NameAbove
}
