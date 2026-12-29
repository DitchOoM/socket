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
import com.ditchoom.io.loop.testkit.script.ScriptedSystem.Pace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals

/** 64 connections that move 1 MiB each, in segments of 64 KiB as the network hands them over: what a server's loop is asked for each way. */
class TcpBulkScriptTests {
    /** Each time the loop sleeps, every connection has another 64 KiB to read. */
    private fun upload(
        runsOn: RunsOn,
        pace: Pace,
    ): Calls {
        val rig = ScriptedTcpLoop(runsOn)
        rig.system.pace = pace
        val sockets = List(CONNECTIONS) { rig.connection(Conduct.Takes) }
        rig.system.whenIdle { rig.system.begin() }
        repeat(SEGMENTS) { rig.system.whenIdle { sockets.forEach { it.arrive(SEGMENT.toLong()) } } }
        rig.run()
        assertEquals(CONNECTIONS * SEGMENTS * SEGMENT.toLong(), sockets.sumOf { it.taken })
        return rig.system.count()
    }

    /** Each connection is written 64 KiB at a time, and each time the loop sleeps every socket has room for as much. */
    private fun download(pace: Pace): Calls {
        val rig = ScriptedTcpLoop(RunsOn.ItsCaller)
        rig.system.pace = pace
        val connections = List(CONNECTIONS) { rig.connect() }
        val callers = CoroutineScope(rig.on.callers)
        val buffer = { BufferFactory.managed().allocate(SEGMENT.bytes).also { it.setLimit(SEGMENT) } as BaseJvmBuffer }
        rig.system.whenIdle {
            rig.system.begin()
            for (connection in connections) {
                connection.channel.socket.roomFor(SEGMENT.toLong())
                callers.launch(start = CoroutineStart.UNDISPATCHED) { repeat(SEGMENTS) { connection.itsSeat.writer.write(buffer()) } }
            }
        }
        repeat(SEGMENTS - 1) { rig.system.whenIdle { connections.forEach { it.channel.socket.makeRoom(SEGMENT.toLong()) } } }
        rig.run()
        assertEquals(CONNECTIONS * SEGMENTS * SEGMENT.toLong(), connections.sumOf { it.channel.socket.written })
        return rig.system.count()
    }

    @Test
    fun anUploadReadByCallersCostsWhatItDid() {
        assertEquals(UPLOAD_LOOP_FASTER, upload(RunsOn.ItsCaller, Pace.LoopIsFaster))
        assertEquals(UPLOAD_CALLERS_FASTER, upload(RunsOn.ItsCaller, Pace.CallersAreFaster))
    }

    @Test
    fun anUploadReadOnTheLoopCostsWhatItDid() = assertEquals(UPLOAD_ON_THE_LOOP, upload(RunsOn.TheLoop, Pace.LoopIsFaster))

    @Test
    fun aDownloadCostsWhatItDidWhereTheLoopIsFaster() = assertEquals(DOWNLOAD_LOOP_FASTER, download(Pace.LoopIsFaster))

    @Test
    fun aDownloadCostsWhatItDidWhereTheCallersAreFaster() = assertEquals(DOWNLOAD_CALLERS_FASTER, download(Pace.CallersAreFaster))

    private companion object {
        const val CONNECTIONS = 64
        const val SEGMENTS = 16
        const val SEGMENT = 64 * 1024
        val UPLOAD_LOOP_FASTER = Calls(waits = 80, watches = 128, reads = 1088, emptyReads = 64, wakes = 64)
        val UPLOAD_CALLERS_FASTER = Calls(waits = 17, watches = 128, reads = 1088, emptyReads = 64, wakes = 1)
        val UPLOAD_ON_THE_LOOP = Calls(waits = 16, reads = 2048, emptyReads = 1024)
        val DOWNLOAD_LOOP_FASTER = Calls(waits = 912, watches = 1920, writes = 1984, fullWrites = 960, wakes = 897)
        val DOWNLOAD_CALLERS_FASTER = Calls(waits = 30, watches = 1920, writes = 1984, fullWrites = 960, wakes = 15)
    }
}
