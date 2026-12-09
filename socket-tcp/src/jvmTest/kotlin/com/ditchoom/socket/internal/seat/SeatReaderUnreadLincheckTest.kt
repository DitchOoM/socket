package com.ditchoom.socket.internal.seat

import com.ditchoom.buffer.PlatformBuffer
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test

/**
 * [SeatReader.unread] against a close from another thread, model checked. The caller reads (the channel always has a
 * chunk, so every read is inline) and either consumes a chunk and gives it back or leaves it unread; a closer fails the
 * reader at any point. [Validate]: no chunk is given back twice, consumed chunks are the script's prefix in order (an
 * unread chunk comes back first), a chunk left unread is given back only by a close, and after a close every chunk the
 * channel handed out has gone back exactly once: none is lost in the read-ahead slot.
 */
class SeatReaderUnreadModel {
    private val channel = ScriptedChannel().also { it.send(CHUNKS) }
    private val chunks = CountingChunks()
    private val reader = SeatReader(channel, chunks, { error("the channel always has a chunk") })
    private val consumed = ConcurrentLinkedQueue<Int>()
    private val failures = ConcurrentLinkedQueue<String>()

    @Volatile
    private var closed = false

    private suspend fun take(): PlatformBuffer? =
        try {
            reader.read { EndOfStream() }
        } catch (_: Closed) {
            null
        } catch (e: Throwable) {
            failures += e.toString()
            null
        }

    @Operation(nonParallelGroup = CALLER)
    suspend fun consume() {
        val bytes = take() ?: return
        consumed += (bytes as Counted).first
        chunks.giveBack(bytes)
    }

    @Operation(nonParallelGroup = CALLER)
    suspend fun leaveUnread() {
        val bytes = take() ?: return
        reader.unread(bytes)
    }

    @Operation(nonParallelGroup = CLOSER)
    fun close() {
        closed = true
        reader.fail(Closed())
    }

    @Validate
    fun eachChunkGoesBackOnceAndNoneIsLost() {
        check(failures.isEmpty()) { "a read failed with something other than the close: $failures" }
        val given = chunks.given.toList()
        val twice = given.filter { it.frees.get() > 1 }.map { it.first }
        check(twice.isEmpty()) { "chunk(s) $twice given back twice" }
        val ids = consumed.toList()
        check(ids == ids.indices.toList()) { "consumed $ids: a chunk was skipped, repeated or reordered" }
        val notConsumed = given.filter { it.first !in ids }
        if (closed) {
            val kept = given.filter { it.frees.get() == 0 }.map { it.first }
            check(kept.isEmpty()) { "chunk(s) $kept never given back after the close: lost" }
        } else {
            val freed = notConsumed.filter { it.frees.get() > 0 }.map { it.first }
            check(freed.isEmpty()) { "chunk(s) $freed left unread were given back with nobody closing: lost" }
        }
    }

    private companion object {
        const val CHUNKS = 16
        const val CALLER = "caller"
        const val CLOSER = "closer"
    }
}

class SeatReaderUnreadLincheckTest {
    @Test
    fun anUnreadRacingACloseGivesEveryChunkBackExactlyOnce() {
        ModelCheckingOptions()
            .iterations(50)
            .invocationsPerIteration(2000)
            .threads(2)
            .actorsPerThread(3)
            .addCustomScenario {
                // The read takes a chunk, the close lands, then the unread: the chunk must go back, not into the slot.
                parallel {
                    thread { actor(SeatReaderUnreadModel::leaveUnread) }
                    thread { actor(SeatReaderUnreadModel::close) }
                }
            }.addCustomScenario {
                // An unread, then a close while the next read holds that chunk.
                parallel {
                    thread {
                        actor(SeatReaderUnreadModel::leaveUnread)
                        actor(SeatReaderUnreadModel::leaveUnread)
                    }
                    thread { actor(SeatReaderUnreadModel::close) }
                }
            }.check(SeatReaderUnreadModel::class.java)
    }
}
