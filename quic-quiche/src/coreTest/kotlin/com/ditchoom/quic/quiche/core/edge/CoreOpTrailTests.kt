package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.observe.Landed
import com.ditchoom.quic.quiche.core.observe.OpKind
import com.ditchoom.quic.quiche.core.observe.OpOutcome
import com.ditchoom.quic.quiche.core.observe.OpRecord
import com.ditchoom.quic.quiche.core.observe.OpStage
import com.ditchoom.quic.quiche.core.observe.pendingTrails
import com.ditchoom.quic.quiche.core.observe.records
import com.ditchoom.quic.quiche.core.observe.said
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A connection's operation trail names the stage an operation never reached, and a completed one leaves every stage in order. */
class CoreOpTrailTests {
    private val loops = LoopSet(1, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aReadWhoseWakeNeverComesIsNamedParkedAndNeverWoken() =
        recordedBlocking {
            withCoreEchoServer { server ->
                val client = connectCore(server.port, loops = loops)
                val stream = client.connection.openStream()
                // Nothing is written, so nothing is echoed: the read parks and its wake is withheld.
                val read = async(start = CoroutineStart.UNDISPATCHED) { stream.read(READ_BOUND) }
                val parked = awaitStage<OpStage.Parked>(client, OpKind.Read)
                val pending =
                    pendingTrails(
                        client.conn.ops.trail
                            .records(),
                        client.conn.ops.now(),
                    )
                println("[op trail] the silent read: ${pending.joinToString(" | ")}")
                val line = pending.single { it.startsWith("read #${parked.mark.id} ") }
                assertTrue(line.contains("SUBMITTED("), line)
                assertTrue(line.contains("PARKED(deadline in ${READ_BOUND.inWholeMilliseconds} ms)"), line)
                assertTrue(line.endsWith("never WOKEN"), line)
                read.cancel()
                client.connection.close(QuicError.NoError)
            }
        }

    @Test
    fun anEchoedReadLeavesEveryStageInOrder() =
        recordedBlocking {
            withCoreEchoServer { server ->
                val client = connectCore(server.port, loops = loops)
                val stream = client.connection.openStream()
                val read = async(start = CoroutineStart.UNDISPATCHED) { stream.read(READ_BOUND) }
                val parked = awaitStage<OpStage.Parked>(client, OpKind.Read)
                val payload =
                    BufferFactory.deterministic().allocate(PAYLOAD.bytes).apply {
                        writeBytes(ByteArray(PAYLOAD) { it.toByte() })
                        resetForRead()
                    }
                stream.writeAvailable(payload, READ_BOUND)
                val got = assertIs<ReadBuffer>(read.await().bufferOrNull())
                // The waker writes the wake after the read resumed: the trail shows the completion once it is written.
                awaitStage<OpStage.Completed>(client, OpKind.Read)
                val records =
                    client.conn.ops.trail
                        .records()
                val stages = records.filter { it.mark == parked.mark }.map { it.stage }
                assertEquals(
                    listOf("Submitted", "Parked", "Woken", "Resumed", "Completed"),
                    stages.map { it::class.simpleName },
                    stages.joinToString { it.said() },
                )
                assertEquals(Landed.First, assertIs<OpStage.Woken>(stages[2]).landing)
                val completed = assertIs<OpStage.Completed>(stages[4])
                assertEquals(OpOutcome.Data, completed.outcome)
                assertEquals(got.remaining().toLong(), completed.value)
                val write = records.filter { it.mark.kind == OpKind.Write }.map { it.stage::class.simpleName }
                assertEquals("Submitted", write.first(), "$write")
                assertEquals(listOf("Woken", "Resumed", "Completed"), write.takeLast(3), "$write")
                assertEquals(
                    emptyList(),
                    pendingTrails(
                        records,
                        client.conn.ops.now(),
                    ),
                )
                got.freeIfNeeded()
                client.connection.close(QuicError.NoError)
            }
        }

    /** The first [S] record of an operation of [kind] on [client]'s connection, once one is written. */
    private suspend inline fun <reified S : OpStage> awaitStage(
        client: CoreClient,
        kind: OpKind,
    ): OpRecord =
        withTimeout(AWAIT) {
            var found =
                client.conn.ops.trail
                    .records()
                    .firstOrNull { it.mark.kind == kind && it.stage is S }
            while (found == null) {
                delay(1.milliseconds)
                found =
                    client.conn.ops.trail
                        .records()
                        .firstOrNull { it.mark.kind == kind && it.stage is S }
            }
            found
        }

    private companion object {
        const val PAYLOAD = 100
        val READ_BOUND = 30.seconds
        val AWAIT = 10.seconds
    }
}
