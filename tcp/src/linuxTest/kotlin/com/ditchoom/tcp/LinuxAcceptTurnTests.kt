package com.ditchoom.tcp

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.LocalPort
import com.ditchoom.io.chunk.InlineRun
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import platform.posix.EBADF
import platform.posix.ECONNABORTED
import platform.posix.close
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Native Linux's accept loop with a queue that is never empty: how many accepts are made before anybody else on the collector's thread has a turn.
 * The engine is a script whose accepts answer at once; each connection is gone already, so none has to be made.
 */
class LinuxAcceptTurnTests {
    private class FullQueue(
        private val answer: () -> Int,
    ) : ListenerEngine {
        private var bound = NONE

        override fun adopt(fd: Int) {
            bound = fd
        }

        override fun isOpen(): Boolean = bound != NONE

        override suspend fun accept(): Int = answer()

        override fun plain(
            fd: Int,
            config: TcpConfig,
        ): TcpConnection = error("no accept of this script gives a connection")

        override suspend fun secured(
            fd: Int,
            config: TcpConfig,
            tls: LinuxServerTls,
            arrival: Arrival,
        ): TcpConnection = error("no accept of this script gives a connection")

        override fun close() {
            if (bound != NONE) close(bound)
            bound = NONE
        }
    }

    @Test
    fun aFullAcceptQueueLetsOthersHaveATurn() =
        runTest {
            var accepts = 0
            var atTheirTurn = 0
            val listener =
                LinuxAccepting(
                    TcpConfig.Default,
                    FullQueue { if (atTheirTurn > 0 || accepts == MOST) -EBADF else -ECONNABORTED.also { accepts++ } },
                    LinuxServerTls::of,
                )
            val flow = listener.bind(BindTo.loopback(LocalPort.Ephemeral), Backlog.OsDefault)
            launch { atTheirTurn = accepts }
            flow.collect { }
            listener.close()
            assertTrue(atTheirTurn in 1..InlineRun.LONGEST, "$atTheirTurn accepts before anybody else had a turn")
        }

    private companion object {
        const val NONE = -1
        const val MOST = 10_000
    }
}
