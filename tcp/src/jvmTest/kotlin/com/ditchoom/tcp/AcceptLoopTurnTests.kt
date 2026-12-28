package com.ditchoom.tcp

import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.testkit.virtualClocks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The JVM listener's accept loop with a connection queued at every accept, on a dispatcher of one thread. */
class AcceptLoopTurnTests {
    private var closedBound = 0

    private fun loop() =
        AcceptLoop(
            pause = AcceptPause(TestCoroutineScheduler().virtualClocks()),
            told = { },
            endedBy = { },
            closeBound = { closedBound++ },
        )

    /** At most as many accepts in a row as reads or writes ([InlineRun]). */
    @Test
    fun aServerThatTakesManyConnectionsInARowGivesOtherWorkItsTurn() {
        var accepted = 0
        var atTheirTurn = 0
        runBlocking {
            loop().run(
                isListening = { accepted < MANY },
                accept = { Found.Connection(++accepted) },
                deliver = { if (it == 1) launch { atTheirTurn = accepted } },
            )
        }
        assertEquals(MANY, accepted)
        assertTrue(atTheirTurn in 1..InlineRun.LONGEST, "$atTheirTurn connections were accepted before other work had its turn")
    }

    /** The turn is a point where a cancelled collector leaves: it closes the listener there, as it does in an accept, and holds no connection. */
    @Test
    fun aCollectorCancelledAtTheTurnClosesTheListener() {
        var accepted = 0
        var delivered = 0
        try {
            runBlocking {
                loop().run(
                    isListening = { accepted < MANY },
                    accept = { Found.Connection(++accepted) },
                    deliver = {
                        delivered++
                        if (it == 1) cancel()
                    },
                )
            }
        } catch (_: CancellationException) {
        }
        assertEquals(1, closedBound)
        assertEquals(accepted, delivered, "a connection was accepted and not delivered")
        assertTrue(accepted <= InlineRun.LONGEST, "$accepted were accepted after the cancel")
    }

    private companion object {
        const val MANY = 10_000
    }
}
