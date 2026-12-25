package com.ditchoom.network

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * macOS tells every routing socket of a lookup that found no route. The monitor's own look at the network makes such a lookup on a host
 * without an IPv6 route, so a monitor that took the miss for a change looked again because it had looked, without end.
 */
class RouteMissIsNoChangeTest {
    @Test
    fun onlyAMissIsNoChange() =
        assertEquals(
            listOf(DARWIN_RTM_MISS),
            (0..255).filter { darwinRoutingMessage(it) == RoutingRecv.Nothing },
        )

    /** The reader itself, on a socket pair: the misses before a change are not counted, and the change is. */
    @Test
    fun theReaderCountsTheChangeAndNotTheMissesBeforeIt() {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        if (!os.contains("linux") && !os.contains("mac")) {
            println("[TEST-SKIPPED] site=RouteMissIsNoChangeTest reason=host-has-no-routing-socket detail=os.name=$os")
            return
        }
        val pair = Datagrams()
        val monitor = StandInMonitor(pair.read)
        try {
            repeat(MISSES) { pair.send(DARWIN_RTM_MISS) }
            pair.send(RTM_ADD)
            runBlocking { withTimeout(10.seconds) { assertEquals(1L, monitor.observationCount.first { it > 0L }) } }
        } finally {
            monitor.close()
            pair.close()
        }
    }

    private class StandInMonitor(
        private val fd: Int,
    ) : FfmRoutingSocketNetworkMonitor() {
        override val passing: PassingErrnos get() = PassingErrnos(nothingThere = 0, messagesLost = 0)

        init {
            start()
        }

        override fun openRoutingSocket(): Int = fd

        override fun said(scratch: MemorySegment): RoutingRecv = darwinRoutingMessage(scratch.get(JAVA_BYTE, 3).toInt())
    }

    /** Two ends of a datagram socket pair. The monitor closes [read]. */
    private class Datagrams {
        val read: Int
        private val write: Int

        init {
            Arena.ofConfined().use { arena ->
                val ends = arena.allocate(2L * JAVA_INT.byteSize())
                check(PAIR.invokeWithArguments(AF_UNIX, SOCK_DGRAM, 0, ends) == 0) { "socketpair() failed" }
                read = ends.get(JAVA_INT, 0)
                write = ends.get(JAVA_INT, JAVA_INT.byteSize())
            }
        }

        /** A routing message's first four bytes: its length, its version and its [type]. */
        fun send(type: Int) =
            Arena.ofConfined().use { arena ->
                val message = arena.allocate(HEAD)
                message.set(JAVA_BYTE, 3, type.toByte())
                check(SEND.invokeWithArguments(write, message, HEAD, 0) == HEAD) { "send() failed" }
            }

        fun close() {
            CLOSE.invokeWithArguments(write)
        }
    }

    private companion object {
        const val MISSES = 5
        const val RTM_ADD = 1
        const val AF_UNIX = 1
        const val SOCK_DGRAM = 2
        const val HEAD = 4L

        fun libc(
            name: String,
            desc: FunctionDescriptor,
        ) = Linker.nativeLinker().let { it.downcallHandle(it.defaultLookup().find(name).orElseThrow(), desc) }

        val PAIR = libc("socketpair", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS))
        val SEND = libc("send", FunctionDescriptor.of(JAVA_LONG, JAVA_INT, ADDRESS, JAVA_LONG, JAVA_INT))
        val CLOSE = libc("close", FunctionDescriptor.of(JAVA_INT, JAVA_INT))
    }
}
