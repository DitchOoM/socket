package com.ditchoom.io.datagram

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.chunk.InlineRun
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** An endpoint with a datagram at every receive never suspends its receiver: the others of the thread have their turn all the same, whatever the endpoint. */
class DatagramTurnsTests {
    /** Lends the same datagram [count] times at once, and ends. */
    private class Flooded(
        count: Int,
    ) : DatagramReceiver {
        var left = count
        private val lender = DatagramLender()
        private val payload = BufferFactory.Default.allocate(1.bytes)

        override val inARow = InlineRun()

        override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
            if (left == 0) return DatagramReceipt.Closed()
            left--
            return lender.lend(payload, FROM, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
        }
    }

    @Test
    fun receiveEachGivesOtherWorkItsTurn() =
        runTest {
            val flooded = Flooded(MANY)
            var atTheirTurn = 0
            launch { atTheirTurn = MANY - flooded.left }
            assertIs<DatagramReceipt.Closed>(flooded.receiveEach { })
            assertTrue(atTheirTurn in 1..InlineRun.LONGEST, "$atTheirTurn were received before other work had its turn")
        }

    @Test
    fun oneReceiveAfterAnotherGivesOtherWorkItsTurn() =
        runTest {
            val flooded = Flooded(MANY)
            var atTheirTurn = 0
            launch { atTheirTurn = MANY - flooded.left }
            repeat(MANY) { assertIs<DatagramReceipt.Received<Unit>>(flooded.receive { }) }
            assertTrue(atTheirTurn in 1..InlineRun.LONGEST, "$atTheirTurn were received before other work had its turn")
        }

    private companion object {
        const val MANY = 1_000
        val FROM = SocketAddress(IpAddress("192.0.2.1"), Port(9))
    }
}
