package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.stream.Streams
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.stream.code
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import kotlin.test.assertIs

/**
 * Hands quiche [payload] on [stream] by whoever is inside the connection. A stream's own writes are always the loop's to hand
 * over, so a test that needs a caller's thread to send a datagram in place submits this with
 * [com.ditchoom.quic.quiche.core.conn.CallerPlace.MayEnter].
 */
internal class SendsFromInside(
    private val stream: QuicStreamId,
    private val payload: PlatformBuffer,
) : ConnWork() {
    override fun run(inside: Inside) {
        val send = assertIs<Streams.Open>(inside.streams.state).send
        val length = payload.remaining()
        val address = NativeBytes.writingTo(payload, { it }) { error("the payload is not native memory") }
        val step = send.send(stream, address, length, WriteEnd.More)
        val took = step.code()
        check(took == length) { "quiche took $took of $length bytes" }
        payload.freeIfNeeded()
    }

    override fun gone(end: ConnEnd) = payload.freeIfNeeded()
}
