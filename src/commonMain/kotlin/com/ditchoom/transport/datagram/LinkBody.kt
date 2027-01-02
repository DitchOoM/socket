@file:OptIn(ExperimentalSansIoApi::class, ProtocolAuthor::class)

package com.ditchoom.transport.datagram

import com.ditchoom.io.datagram.DatagramInbox
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramOutbox
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.datagram.kind
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi

/** Why a link's close or flush failed: the socket refused for [refusal]. */
@InternalSocketApi
class LinkRefused(
    val refusal: DatagramRefusal,
) : Failure {
    override val kind: FailureKind get() = refusal.kind

    override fun toString(): String = "Failure/LinkRefused($refusal)"
}

/**
 * What a link is, to its owner: the queue is the outbox, the sockets are the link's. Open for a holder that shares the link with
 * threads of its own (a channel driven by the link's wakes): it says when the inbox may be freed ([freeInbox]) and guards the calls
 * it makes into the link.
 */
@InternalSocketApi
open class LinkBody(
    private val link: DatagramLink,
    private val outbox: DatagramOutbox,
    private val inbox: DatagramInbox,
) : UdpBody {
    override fun flushQueued(): Flush {
        if (outbox.count == 0) return Flush.Drained
        return when (val sent = link.send(outbox)) {
            is SendResult.Took -> {
                outbox.consume(sent.count)
                if (outbox.count == 0) Flush.Drained else Flush.Waiting
            }
            is SendResult.Refused -> Flush.Stuck(LinkRefused(sent.refusal))
        }
    }

    override fun queuedNow(): List<PeerNotSent> {
        if (outbox.count == 0) return emptyList()
        val byPeer = LinkedHashMap<PeerKey, Int>()
        for (i in 0 until outbox.count) {
            val peer = outbox.target(i)
            byPeer[peer] = (byPeer[peer] ?: 0) + 1
        }
        return byPeer.map { (peer, count) -> PeerNotSent(peer, count) }
    }

    override fun discardQueued() = outbox.clear()

    override fun closeSockets(): Failure? {
        val failure: Failure? =
            try {
                when (val closed = link.close()) {
                    LinkClosed.Closed -> null
                    is LinkClosed.Failed -> LinkRefused(closed.refusal)
                }
            } catch (t: Throwable) {
                End.Threw(t)
            }
        outbox.free()
        freeInbox()
        return failure
    }

    /** Gives the inbox's memory back: at the close, or later for a holder whose reader still has a datagram lent. */
    protected open fun freeInbox() = inbox.free()
}
