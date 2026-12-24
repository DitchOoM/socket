package com.ditchoom.quic.trace

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.outcome.Value

/**
 * When what a [QuicTraceCapture] records leaves the thread that serves the connection: [Gathered] in memory and handed on by
 * another thread, or [Through], before the connection goes on.
 */
sealed interface RecordingWrites {
    /**
     * The connection's thread copies what it records into memory and goes on; other threads, which give way to it, call the
     * sink and write the qlog, at once when nothing waits and some 10 ms later at most while records keep coming. The default:
     * recording costs a connection almost nothing.
     *
     * A process that is killed, or dies of a native fault, takes what still waited with it. One that ends normally, or by an
     * uncaught exception on Android and Kotlin/Native, hands it on first, for 2 s at most in all. For that the library sets the process's
     * uncaught-exception handler with the first recording, for good, and calls the one it found there after its own work; it waits for nothing
     * while nothing records.
     *
     * **One memory for equal values.** Every connection whose capture says the same [memory] from the same [bufferFactory] gathers in one memory,
     * whoever made the captures, so a capture built for each connect costs nothing more, and [Default] is 8 MiB for the whole process.
     * It is made with the first such connection and freed once none is left and the sinks took what waited. When it is full the oldest
     * datagrams keep their time and length and lose their bytes (`TraceEvent.DgramOverwritten`). Each sink is called by one thread at a time, on
     * 64 of the process at most, so one that blocks holds up no other connection's close, and loses its own oldest. The others have an equal share
     * of the room each, smaller for every one that is stuck: more than that in one burst, before the sinks are called, loses its oldest too. While 64
     * are stuck the other sinks are not called either: they lose their oldest and are told, and the connections go on. A sink that has not
     * taken what waits 5 s after its last connection closed keeps the newest of it at most. About 1,000 such sinks are held; past that the
     * oldest that is not being called is let go of, never called again, and the next trace recorded says how many were so far, in a `TraceEvent.Drop`
     * of type `com.ditchoom.quic.quiche.trace.TraceDeliveryQueue.SinksLetGo`.
     *
     * [bufferFactory] is the recording's own, never a connection's: a sink that is stuck may hold the memory after every connection closed, so
     * [bufferFactory] must outlive that: `Quiche.awaitMemoryBack` returns once the memory is back.
     *
     * Beside [memory], not from [bufferFactory]: 32 bytes of the runtime's heap for each 128 of it (2 MiB for the default), and what
     * waits for slow sinks, one small object for each such entry (up to eight times as many where a thousand sinks are stuck); and 512 KiB of the QUIC library's own memory for each connection that writes a
     * qlog, 128 of them in a process (64 MiB) at most.
     */
    @Value
    class Gathered private constructor(
        val memory: ByteCount,
        val bufferFactory: BufferFactory,
    ) : RecordingWrites {
        /** What [of] made. */
        sealed interface Made {
            /** [writes] holds the memory asked for. */
            @Value
            class Ok(
                val writes: Gathered,
            ) : Made

            /** [given] is not between [least] and [most]. */
            @Value
            class OutOfRange(
                val given: ByteCount,
                val least: ByteCount,
                val most: ByteCount,
            ) : Made
        }

        companion object {
            /** 64 KiB: a little more than the datagrams of one round trip of a slow connection. */
            private val Least = (64 * 1024).bytes

            /** 1 GiB, what one buffer holds with room for its bookkeeping. */
            private val Most = (1024 * 1024 * 1024).bytes

            /** 8 MiB: two seconds of a transfer at 4 MB/s, so a sink may stop for that long and lose nothing. */
            val Default: Gathered = Gathered((8 * 1024 * 1024).bytes, bufferFactory = BufferPool.io)

            /** Gathers in [memory] made by [bufferFactory], from 64 KiB to 1 GiB; [Made.OutOfRange] otherwise. */
            fun of(
                memory: ByteCount,
                bufferFactory: BufferFactory = BufferPool.io,
            ): Made =
                if (memory < Least || memory > Most) {
                    Made.OutOfRange(memory, Least, Most)
                } else {
                    Made.Ok(Gathered(memory, bufferFactory))
                }
        }
    }

    /**
     * Every event is in the sink, and every qlog record in its file, before the connection goes on, so a process killed at any
     * moment leaves all it recorded. For test runs that kill their processes: the sink and the disk are waited for
     * by the thread that serves the connection and every other connection on it, and a sink that blocks stops them all.
     */
    data object Through : RecordingWrites
}
