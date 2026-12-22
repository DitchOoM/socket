@file:OptIn(InternalQnetApi::class)

package com.ditchoom.udp.natives

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.nativeMemoryAccess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class QnetStrerrorTests {
    private val calls = qnetCallsOfThisRuntime()

    @Test
    fun textOfAnErrnoIsWrittenNulTerminatedAndItsLengthReturned() {
        val buffer = BufferFactory.deterministic().allocate(256.bytes)
        try {
            val address = assertNotNull(buffer.nativeMemoryAccess).nativeAddress.toLong()
            val length = calls.strerror(EINVAL, address, 256)
            assertTrue(length > 0, "length $length")
            assertEquals(0, buffer.get(length).toInt(), "the text ends with a NUL")
        } finally {
            buffer.freeNativeMemory()
        }
    }

    @Test
    fun noRoomIsRefusedAsInvalid() {
        val buffer = BufferFactory.deterministic().allocate(8.bytes)
        try {
            val address = assertNotNull(buffer.nativeMemoryAccess).nativeAddress.toLong()
            assertEquals(-QnetCodes.QN_EINVAL, calls.strerror(EINVAL, address, 0))
        } finally {
            buffer.freeNativeMemory()
        }
    }

    private companion object {
        const val EINVAL = 22
    }
}
