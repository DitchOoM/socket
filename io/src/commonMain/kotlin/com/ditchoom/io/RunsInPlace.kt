@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.buffer.pool.segmentsRunTotal
import com.ditchoom.buffer.pool.segmentsRunWindow
import com.ditchoom.buffer.unwrapFully

/**
 * Every run of these segments at once, in place, valid until they are closed. A run is lent as its memory's own cursor, one at a time; runs
 * that lie in the same memory (messages cut from one receive chunk) get a slice each, so that no run moves another one's cursor.
 */
internal fun ByteSegments.runsInPlace(): List<ReadBuffer> {
    val handle = handleOf(this)
    val total = segmentsRunTotal(handle)
    val runs = ArrayList<ReadBuffer>(total)
    for (run in 0 until total) {
        val window = segmentsRunWindow(handle, run, 0)
        val sharedWith = runs.indexOfFirst { it === window }
        if (sharedWith < 0) {
            runs += window
        } else {
            runs[sharedWith] = segmentsRunWindow(handle, sharedWith, 0).sliceOfUnread()
            runs += segmentsRunWindow(handle, run, 0).sliceOfUnread()
        }
    }
    return runs
}

private fun ReadBuffer.sliceOfUnread(): ReadBuffer = unwrapFully().slice(position(), remaining(), byteOrder)
