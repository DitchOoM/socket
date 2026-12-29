@file:OptIn(
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.tcp.script

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.loop.testkit.script.Calls
import com.ditchoom.io.loop.testkit.script.Conduct
import com.ditchoom.io.loop.testkit.script.Others
import com.ditchoom.io.loop.testkit.script.ScriptedLoop
import com.ditchoom.io.loop.testkit.script.Waited
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals

/** What writes cost TCP's loop on the JVM, and what many of them let a small echo wait: exact numbers over a scripted system. */
class TcpWritesScriptTests {
    private val rig = ScriptedTcpLoop(RunsOn.ItsCaller)
    private val system = rig.system
    private val callers = CoroutineScope(rig.on.callers)

    private fun ScriptedTcpConnection.writes(bytes: Int) {
        val buffer = BufferFactory.managed().allocate(bytes.bytes).also { it.setLimit(bytes) }
        callers.launch(start = CoroutineStart.UNDISPATCHED) { itsSeat.writer.write(buffer as BaseJvmBuffer) }
    }

    /** The caller's thread writes it all, and the loop hears nothing of it. */
    @Test
    fun aWriteTheSocketTakesWholeIsOneCall() {
        val connection = rig.connect()
        system.whenIdle {
            system.begin()
            connection.writes(CHUNK)
        }
        rig.run()
        assertEquals(CHUNK.toLong(), connection.channel.socket.written)
        assertEquals(Calls(writes = 1), system.count())
    }

    /** 64 KiB to a socket that takes 16 KiB, and as much again each time the loop has gone to sleep. */
    @Test
    fun aWriteTheSocketTakesInFourPartsCostsWhatItDid() {
        val connection = rig.connect()
        val socket = connection.channel.socket
        system.whenIdle {
            system.begin()
            socket.roomFor(CHUNK / 4L)
            connection.writes(CHUNK)
        }
        repeat(3) { system.whenIdle { socket.makeRoom(CHUNK / 4L) } }
        rig.run()
        assertEquals(CHUNK.toLong(), socket.written)
        assertEquals(FOUR_PARTS, system.count())
    }

    /** Writes of 64 KiB are queued behind a full socket, which then has room for all, just before an echo's message comes: what the echo waits for. */
    private fun echoBesideWrites(): Others {
        val rig = ScriptedTcpLoop(RunsOn.ItsCaller)
        val busy = rig.connect()
        val echo = rig.connection(Conduct.Answers)
        val callers = CoroutineScope(rig.on.callers)
        val system = rig.system
        system.whenIdle { busy.channel.socket.roomFor(0) }
        repeat(WRITERS) {
            system.whenIdle {
                val buffer = BufferFactory.managed().allocate(CHUNK.bytes).also { it.setLimit(CHUNK) }
                callers.launch(start = CoroutineStart.UNDISPATCHED) { busy.itsSeat.writer.write(buffer as BaseJvmBuffer) }
            }
        }
        system.whenIdle {
            system.begin()
            busy.channel.socket.makeRoom(Long.MAX_VALUE)
            echo.arrive(ScriptedLoop.MESSAGE)
        }
        rig.run()
        return when (val waited = system.waited(echo).single()) {
            is Waited.Served -> waited.others
            is Waited.NeverServed -> error("never served: $waited")
        }
    }

    @Test
    fun manyWritesLetAnEchoWaitNoLongerThanTheyDid() = assertEquals(BESIDE_WRITES, echoBesideWrites())

    private companion object {
        const val CHUNK = 64 * 1024
        const val WRITERS = 200
        val FOUR_PARTS = Calls(waits = 4, watches = 2, writes = 4, wakes = 1)

        /** All of the queue in one call: only the room of the socket, which a real one keeps small, bounds it. */
        val BESIDE_WRITES = Others(reads = 0, writes = 1, bytes = WRITERS * CHUNK.toLong(), turns = 0)
    }
}
