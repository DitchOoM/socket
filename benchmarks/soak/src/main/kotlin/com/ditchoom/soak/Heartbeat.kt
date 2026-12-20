package com.ditchoom.soak

import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.Failure
import com.ditchoom.quic.QuicConnectionLife
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds

/**
 * A heartbeat of the watchtower: a long-lived QUIC connection with one stream on which a 16-byte frame is sent every second and
 * must come back echoed. The watchtower is told when each ping goes out and when its echo is whole; a ping unanswered for 2.5 s
 * starts a capture. Ends with the run ([stop]) or when the connection ends, and then begins again on a new connection.
 */
suspend fun QuicSide.heartbeat(
    idx: Int,
    stop: () -> Boolean,
) {
    val name = "hb$idx"
    while (!stop()) {
        connected(held = true) {
            val conn = this
            val s = conn.openStreamOrNull(kind) ?: return@connected
            val id = nextConn(kind)
            var echoedSeq = -1L
            val verifier =
                FrameVerifier(
                    "heartbeat $idx",
                    onHeader = { null },
                    onFrame = { h -> if (h.type == T_DATA) echoedSeq = h.seq },
                )

            suspend fun send(
                type: Int,
                seq: Long,
                len: Int,
                extra: Long,
            ): Boolean {
                val f = buildFrame(type, id, seq, len, extra)
                var failed: Failure? = null
                s.write(f, Deadline.Within(20.seconds)).fold({ }, { failed = it })
                f.freeIfNeeded()
                return failed == null
            }
            if (!send(T_HELLO, 0, 0, helloExtra(Plan.ECHO, 0, F_HEARTBEAT or F_ANY_END))) return@connected
            var seq = 0L
            while (!stop() && conn.life() is QuicConnectionLife.Open) {
                seq++
                Watchtower.pingSent(name)
                if (!send(T_DATA, seq, 16, 0)) break
                var failed: Failure? = null
                while (echoedSeq < seq && failed == null && !verifier.broken) {
                    s.read(Deadline.Within(20.seconds)) { verifier.feed(unguarded()) }.fold({ }, { failed = it })
                }
                if (failed != null || verifier.broken) {
                    Stats.add("hb.client.broke")
                    break
                }
                val rtt = Watchtower.pingAnswered(name)
                delay(maxOf(0L, 1000L - rtt))
            }
            Watchtower.heartbeatGone(name)
            runCatching { s.send.closeWrite() }
        }
        if (!stop()) delay(1000)
    }
}
