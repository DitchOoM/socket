package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.quiche.CarryOrder
import com.ditchoom.quic.quiche.MultipathByHand
import com.ditchoom.quic.quiche.MultipathId
import com.ditchoom.quic.quiche.PathWrites
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.jvmMigrationSimEnv
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.AllocationWindows
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The multipath calls a turn or a full socket makes allocate nothing, on whichever binding `-PquicheJvmBackend` chose: the open paths are read,
 * a path is held and let go, the carrying one is named, and a call that is refused says so in the same number as one that is not.
 */
class MultipathCallsAllocationTests {
    @Test
    fun whatATurnAsksOfTheOpenPathsAllocatesNothing() =
        recordedBlocking {
            val paths = MultipathByHand.open(jvmMigrationSimEnv())
            try {
                paths.giveIds(1)
                paths.open(1).fold({ }, { error("refused with $it") })
                paths.go()
                val conn = paths.pair.client
                val one = MultipathId(1)
                var sum = 0L

                fun QuicheApi.turn() {
                    sum += readsPaths(paths, conn)
                    sum += connHoldPath(conn, one, PathWrites.Held)
                    sum += connHoldPath(conn, one, PathWrites.Go)
                    sum += connCarryOnPath(conn, CarryOrder.on(one))
                    connMaxPathId(conn).fold({ sum += it.value }, { })
                    // Refused: this path was never opened.
                    connCarryOnPath(conn, CarryOrder.on(MultipathId(2)))
                }
                // The clock is set once around it all: finding a connection's in the pair allocates, and is the test's own.
                val bytes =
                    paths.on(conn) {
                        repeat(WARM_UP) { turn() }
                        AllocationWindows.smallestOf(ROUNDS) { repeat(PER_ROUND) { turn() } }.toDouble() / PER_ROUND
                    }
                println("[multipath calls allocation] %.2f B a turn".format(bytes))
                assertTrue(sum > 0L)
                assertTrue(bytes < 1.0, "a turn's multipath calls allocated %.2f B".format(bytes))
            } finally {
                paths.close()
            }
        }

    private fun QuicheApi.readsPaths(
        paths: MultipathByHand,
        conn: QuicheConn,
    ): Long {
        val open = connPaths(conn, paths.rows.address, 2)
        val read = paths.read
        var sum = 0L
        for (row in 0 until open) {
            val flags = read.flags(row)
            if (flags.proven &&
                !flags.silent &&
                !flags.backup
            ) {
                sum += read.roundTripNanos(row) + read.largestDatagram(row) + read.id(row).value
            }
        }
        return sum
    }

    private companion object {
        const val WARM_UP = 20_000
        const val ROUNDS = 4
        const val PER_ROUND = 5_000
    }
}
