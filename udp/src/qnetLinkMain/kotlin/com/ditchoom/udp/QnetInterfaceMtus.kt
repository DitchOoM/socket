@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.InternalIoApi

/** Reads the host's interface table through qnet, in one call where [EXPECTED_ADDRESSES] hold it; an empty one when the system does not give it. */
internal fun QnetSocketCalls.readInterfaceMtus(factory: BufferFactory): InterfaceMtus {
    val table = InterfaceMtus()
    var room = EXPECTED_ADDRESSES
    while (true) {
        val block = Scratch.of(factory, room * Qn.MTU_RECORD)
        try {
            val there = interfaceMtus(block.address, room)
            if (there <= room) {
                for (i in 0 until there) {
                    val record = i * Qn.MTU_RECORD
                    table.put(keyAt(block.address + record), block.getInt(record + Qn.MTU_BYTES))
                }
                return table
            }
            room = there
        } finally {
            block.free()
        }
    }
}

private const val EXPECTED_ADDRESSES = 64
