package com.ditchoom.quic.quiche

import com.ditchoom.sansio.SystemEntropy
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * The source every connection id is drawn from is shared by the server's receive loop (the SCID of each
 * connection it accepts) and by every established connection's driver (its spare ids), which run on
 * different threads. If two draws can return the same bytes, two connections own one id: the server
 * routes it to whichever claimed it last and the other connection's datagrams go to a driver that
 * cannot read them, so its handshake never completes.
 */
class SystemEntropyNativeTests {
    @Test
    fun threadsDrawingConnectionIdsConcurrentlyNeverDrawTheSameId() {
        val entropy = SystemEntropy.shared
        val workers = 16
        val drawsPerWorker = 50_000
        val drawn =
            recordedBlocking {
                (0 until workers)
                    .map {
                        async(Dispatchers.Default) {
                            // Two longs, exactly what a connection id is: a repeat needs both to repeat.
                            LongArray(drawsPerWorker * 2) { entropy.nextLong() }
                        }
                    }.awaitAll()
            }
        val seen = HashSet<Pair<Long, Long>>(workers * drawsPerWorker)
        var repeats = 0
        for (worker in drawn) {
            for (i in 0 until drawsPerWorker) if (!seen.add(worker[2 * i] to worker[2 * i + 1])) repeats++
        }
        assertEquals(0, repeats, "${workers * drawsPerWorker} connection ids drawn on $workers threads: $repeats repeated an earlier one")
    }

    @Test
    fun everyOwnerDrawsFromTheOneSystemSource() {
        // Each native draw is its own system call with no state of ours, so no owner needs a source to itself.
        assertSame(SystemEntropy.shared, SystemEntropy.unshared())
    }
}
