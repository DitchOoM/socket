@file:OptIn(InternalBufferApi::class, ExperimentalIoApi::class)

package com.ditchoom.leakkit

import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.pool.sharedPoolRunsOut
import com.ditchoom.io.ByteIn
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.read
import com.ditchoom.io.readAll
import com.ditchoom.io.retainAll
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Thrown by [Reader.Throws] out of the block that reads. */
class ReaderThrew : Exception("a reader that throws")

/** What a reader does with the bytes it is given: every way it may leave them. */
enum class Reader {
    KeepsAndCloses,
    ReadsAll,
    ReadsAPart,
    KeepsAPart,
    LeavesIt,
    Throws,
    ;

    suspend fun read(from: ByteIn) {
        when (this) {
            KeepsAndCloses -> from.retainAll(64.KiB).fold({ it.close() }, { fail("not kept: $it") })
            ReadsAll -> from.readAll(64.KiB) { }.fold({ }, { fail("not read: $it") })
            ReadsAPart -> from.read { readByte() }.fold({ }, { fail("not read: $it") })
            KeepsAPart ->
                from
                    .read {
                        readByte().let { }
                        retain().close()
                    }.fold({ }, { fail("not read: $it") })
            LeavesIt -> Unit
            Throws -> throw ReaderThrew()
        }
    }
}

/**
 * Runs [connections] with an owner of its own, once for each way an owner ends: after its shutdown the process's pool has every run back
 * that it lent. The config is the default one, on the pool itself and not on a tracked factory ([leaked]): a slice of pooled memory may
 * take a share of its run, which a factory that stands in front of the pool cannot see. A [ReaderThrew] is the row's own.
 */
suspend fun everyRunComesBack(
    name: String,
    connections: suspend (ConnectionScope) -> Unit,
) {
    for (end in listOf(Shutdown.Graceful(), Shutdown.Immediate)) {
        val before = runsOut()
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default)
        try {
            withTimeout(40.seconds) { connections(owner) }
        } finally {
            owner.shutdown(end)
        }
        // A loop gives its runs back in a turn of its own after the end was answered: a bound no machine's speed comes near.
        withTimeoutOrNull(10.seconds) { while (moreThan(before).isNotEmpty()) delay(5.milliseconds) }
        assertEquals(emptyMap(), moreThan(before), "$name, ${end::class.simpleName}: runs out by size")
    }
}

/**
 * [everyRunComesBack] for a transport whose loops outlive an owner and keep memory of their own (QUIC's: a fixed stock, made at the first
 * connections): no run is lost for each connection. [connections] opens [each] connections or more on the owner it is given; it is run
 * again while the pool lends [each] runs of a size more than before it. The stock is made once, so a run without that growth comes; a
 * run lost with each connection is lost in all of them.
 */
suspend fun noRunIsLostPerConnection(
    name: String,
    each: Int,
    connections: suspend (ConnectionScope) -> Unit,
) {
    for (end in listOf(Shutdown.Graceful(), Shutdown.Immediate)) {
        var grown = emptyMap<Int, Int>()
        for (round in 1..ROUNDS) {
            val before = runsOut()
            val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default)
            try {
                withTimeout(40.seconds) { connections(owner) }
            } finally {
                owner.shutdown(end)
            }
            withTimeoutOrNull(2.seconds) { while (moreThan(before).any { it.value >= each }) delay(5.milliseconds) }
            grown = moreThan(before).filterValues { it >= each }
            if (grown.isEmpty()) break
        }
        assertEquals(emptyMap(), grown, "$name, ${end::class.simpleName}: runs more after every one of $ROUNDS rounds of $each connections")
    }
}

private const val ROUNDS = 4

/** A test of [everyRunComesBack] rows: on real sockets, so off the test's virtual clock. */
fun everyRunTest(rows: suspend () -> Unit) = runTest(timeout = 300.seconds) { withContext(Dispatchers.Default) { rows() } }

/** Runs [block], whose reader may throw: a [ReaderThrew] ends here. */
suspend fun mayThrow(block: suspend () -> Unit) {
    try {
        block()
    } catch (_: ReaderThrew) {
        // The reader's own.
    }
}

private fun runsOut(): Map<Int, Int> = sharedPoolRunsOut().associate { it.runSize to it.out }

private fun moreThan(before: Map<Int, Int>): Map<Int, Int> =
    runsOut().mapValues { (size, n) -> n - (before[size] ?: 0) }.filterValues { it > 0 }
