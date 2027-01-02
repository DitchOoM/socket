@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.tcp.sansio

import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Want
import com.ditchoom.tcp.PlatformTcpListener
import com.ditchoom.tcp.allocate
import com.ditchoom.tcp.asTestConnection
import com.ditchoom.tcp.bindLoopback
import com.ditchoom.tcp.runTestNoTimeSkipping
import com.ditchoom.tcp.transport
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Code that blocks a pump's thread holds up its own connection and no other: accepted connections share the pool, not a thread. */
class BlockedPumpTest {
    @Test
    fun aPumpThatBlocksHoldsUpOnlyItsOwnConnection() =
        runTestNoTimeSkipping {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val server = PlatformTcpListener.allocate()
            val flow = server.bindLoopback()
            val serving =
                CoroutineScope(Dispatchers.Default).launch {
                    flow.collect { accepted ->
                        launch {
                            val session = Session(Blocks(entered, release), Limits.Default, Reconnect.Never)
                            session.runOn(accepted.asTestConnection().transport(TransportConfig.Default)).let { }
                        }
                    }
                }
            withContext(Dispatchers.IO) {
                val port = server.port().number
                Socket("127.0.0.1", port).use { blocked ->
                    blocked.getOutputStream().write(BLOCK)
                    assertTrue(entered.await(10, TimeUnit.SECONDS), "the blocking machine is on its pump")
                    // Every one of these is accepted, pumped and answered while the first pump's thread is held.
                    repeat(OTHERS) {
                        Socket("127.0.0.1", port).use { other ->
                            other.soTimeout = 10_000
                            other.getOutputStream().write(ANSWER)
                            assertEquals(ANSWER, other.getInputStream().read())
                        }
                    }
                    release.countDown()
                    blocked.soTimeout = 10_000
                    assertEquals(BLOCK, blocked.getInputStream().read(), "the blocked connection goes on once its code returned")
                }
            }
            serving.cancel()
            server.close()
        }

    /** Echoes; a [BLOCK] byte first waits for [release], on the pump's own thread. */
    private class Blocks(
        private val entered: CountDownLatch,
        private val release: CountDownLatch,
    ) : MachineFactory {
        override fun verdict(end: Failure): Failure = end

        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine =
            object : Machine {
                private val owed = ArrayDeque<Byte>()

                override fun onBytes(
                    input: Inlet,
                    mark: Mark,
                    now: Nanos,
                ): Want {
                    while (input.bytes.hasRemaining()) {
                        val byte = input.bytes.readByte()
                        if (byte.toInt() == BLOCK) {
                            entered.countDown()
                            release.await()
                        }
                        owed.addLast(byte)
                    }
                    return Want.More
                }

                override fun onFlush(
                    out: Outlet,
                    now: Nanos,
                ): Next {
                    while (owed.isNotEmpty()) out.buffer().writeByte(owed.removeFirst())
                    return Next.Idle
                }

                override fun onEnd(
                    end: Failure,
                    now: Nanos,
                ) = Unit
            }
    }

    private companion object {
        const val BLOCK = 1
        const val ANSWER = 2

        /** More than one pump could be queued behind the blocked one by chance. */
        const val OTHERS = 32
    }
}
