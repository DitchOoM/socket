package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.from
import com.ditchoom.quic.quiche.core.udp.LentThrew
import com.ditchoom.quic.quiche.core.udp.Thrown

/** A link's read of [bytes], sent by [peer], into slot [slot]. */
internal fun ReceiveRecords.put(
    slot: Int,
    bytes: ByteArray,
    peer: PeerKey,
) {
    val start = slot * slotBytes
    // One copy of the datagram, not a checked byte at a time.
    val at = memory.position()
    memory.position(start)
    memory.writeBytes(bytes, 0, bytes.size)
    memory.position(at)
    put(slot, bytes.size, peer)
}

/** A link's read of [length] bytes, whatever the slot holds, sent by [peer], into slot [slot]. */
internal fun ReceiveRecords.put(
    slot: Int,
    length: Int,
    peer: PeerKey,
) {
    fill(slot, slot * slotBytes, length)
    from(slot, peer)
}

/** A read the network or the socket refused for [refusal], as a link says it: a peer's refusal names a peer. */
internal fun refusedRead(refusal: DatagramRefusal): ReceiveResult =
    when (refusal) {
        is DatagramRefusal.PeerRefusal -> ReceiveResult.PeerRefused(PeerKey.Unknown, refusal)
        is DatagramRefusal.PassRefusal -> ReceiveResult.Refused(refusal)
        is DatagramRefusal.OpenRefusal, is DatagramRefusal.NativeAccessClosed -> throw AssertionError("no read is refused for $refusal")
    }

/** A refusal QUIC has no name for, that carries [thrown]. */
internal fun unnamedRefusal(thrown: Throwable): DatagramRefusal.PassRefusal = DatagramRefusal.LinkRefusal.Layer(LentThrew(Thrown(thrown)))
