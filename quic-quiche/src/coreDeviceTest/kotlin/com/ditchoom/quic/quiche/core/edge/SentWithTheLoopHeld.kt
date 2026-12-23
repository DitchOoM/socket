package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.writeBytes
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.observe.OpPlace
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import com.ditchoom.testkit.flight.holdingALoopOnPurpose
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.CountDownLatch

/** What a caller's work that sends came to while the loop could send nothing. */
internal class SentWithTheLoopHeld(
    val place: OpPlace,
    val entered: Long,
    val sendsInPlace: Long,
    /** The sends of the client's socket meanwhile, by thread. */
    val sendsByThread: Map<String, Long>,
) {
    override fun toString() = "place=$place entered=$entered in-place sends=$sendsInPlace sends by thread=$sendsByThread"
}

/**
 * Holds [client]'s loop where its pass begins, outside the connection, and has a caller on [Dispatchers.Default] hand the connection
 * [payload] to send on a new stream. Only that caller can send meanwhile, so where its bytes leave from is the send rule's answer and
 * not this host's timing. The connection must have no other caller. [io] is the client's socket.
 */
internal suspend fun sendWithTheLoopHeld(
    client: CoreClient,
    io: RecordingIo,
    payload: ByteArray,
): SentWithTheLoopHeld =
    withContext(Dispatchers.Default) {
        val stream = client.connection.openStream()
        val held = CompletableDeferred<Unit>()
        val goes = CountDownLatch(1)
        client.loop.port.arm(MonotonicClock.now()) {
            held.complete(Unit)
            holdingALoopOnPurpose("the loop's pass is held where it begins, so only the caller can send") {
                goes.await()
            }
        }
        try {
            held.await()
            val entered = client.conn.counts.enteredInPlace
            val sent = client.loop.callerCounts.sendsInPlace
            val threads = io.sendsByThread()
            val bytes =
                BufferFactory.deterministic().allocate(payload.size.bytes).apply {
                    writeBytes(payload)
                    resetForRead()
                }
            val place = client.conn.placed(SendsFromInside(stream.streamId, bytes), CallerPlace.MayEnter)
            SentWithTheLoopHeld(
                place = place,
                entered = client.conn.counts.enteredInPlace - entered,
                sendsInPlace = client.loop.callerCounts.sendsInPlace - sent,
                sendsByThread = io.sendsByThread().mapValues { it.value - (threads[it.key] ?: 0L) }.filterValues { it > 0L },
            )
        } finally {
            goes.countDown()
        }
    }
