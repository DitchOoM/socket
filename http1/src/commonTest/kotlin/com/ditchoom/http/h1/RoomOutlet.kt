package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.readText
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.testkit.view

/**
 * An outlet that lends [room] bytes at a time, as a link's output does (16 KiB), and takes any linked piece whole whatever the room: what
 * [com.ditchoom.sansio.testkit.MachineHarness] cannot show, since it refuses a link larger than the room.
 */
class RoomOutlet(
    private val room: Int = 16 * 1024,
) : Outlet {
    private val staged: PlatformBuffer = BufferFactory.managed().allocate(room.bytes)
    private val taken = StringBuilder()

    override fun buffer(): PlatformBuffer = staged

    override fun cut(mark: Mark) = Unit

    override fun link(
        body: ByteSegments,
        mark: Mark,
    ): Put {
        stage()
        body.view().let { taken.append(it.readText(it.remaining())) }
        body.close()
        return Put.Taken
    }

    /** What was written since the last call, in order. */
    fun written(): String {
        stage()
        return taken.toString().also { taken.setLength(0) }
    }

    private fun stage() {
        val n = staged.position()
        if (n == 0) return
        staged.resetForRead()
        taken.append(staged.readText(n))
        staged.resetForWrite()
    }
}
