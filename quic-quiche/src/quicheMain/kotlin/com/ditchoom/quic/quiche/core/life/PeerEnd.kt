package com.ditchoom.quic.quiche.core.life

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.quiche.QuichePeerClose
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.NativeBytes

/** Whether the peer closed the connection, and how. */
internal sealed interface PeerEnd {
    data object NotClosed : PeerEnd

    class Closed(
        val end: ConnEnd.ByPeer,
    ) : PeerEnd
}

/** The peer's close of one connection, told with who can have sent it. */
@Confined
internal class PeersWord(
    private val q: QuicheConnRef,
    private val factory: BufferFactory,
    proof: ServerProof,
) {
    private var sent: CloseSender = CloseSender.TheHandshakesPeer(proof)

    /** The datagram that brought the close is one anybody can have written. */
    fun byAnybody() {
        sent = CloseSender.Anybody
    }

    fun end(): PeerEnd = q.peerEnd(factory, sent)
}

/**
 * The peer's CONNECTION_CLOSE as quiche read it, with its frame type and its reason phrase decoded as UTF-8. The phrase
 * is copied through memory of its own length from [factory]; memory without an address leaves it unread.
 */
private fun QuicheConnRef.peerEnd(
    factory: BufferFactory,
    sent: CloseSender,
): PeerEnd =
    when (val close = api.connPeerClose(handle, 0L, 0)) {
        is QuichePeerClose.NotClosed -> PeerEnd.NotClosed
        is QuichePeerClose.Transport ->
            PeerEnd.Closed(ConnEnd.ByPeerTransport(close.error, close.frame, reasonOf(close.reasonLength, factory), sent))
        is QuichePeerClose.Application ->
            PeerEnd.Closed(ConnEnd.ByPeerApplication(close.code, reasonOf(close.reasonLength, factory)))
    }

private fun QuicheConnRef.reasonOf(
    length: Int,
    factory: BufferFactory,
): String {
    if (length == 0) return ""
    val buffer = factory.allocate(length.bytes)
    return when (val made = NativeBytes.of(buffer)) {
        is Addressed.NotAddressable -> {
            buffer.freeNativeMemory()
            ""
        }
        is Addressed.Native ->
            try {
                api.connPeerClose(handle, made.bytes.address, length)
                buffer.position(0)
                buffer.setLimit(length)
                // The peer chose these bytes and the reason is only a diagnostic: an ill-formed one is repaired, never an error while closing.
                buffer.readText(length, Utf8.Lenient)
            } finally {
                made.bytes.free()
            }
    }
}
