package com.ditchoom.udp

import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.DatagramSendError
import platform.posix.EAGAIN
import platform.posix.EIO
import platform.posix.ENOBUFS
import platform.posix.ENOMEM
import platform.posix.EWOULDBLOCK
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertSame

/** What a send's errno means for the next send. */
class PosixSendErrorTests {
    @Test
    fun aFullQueueAndAShortageAreOnlyForNow() {
        for (code in listOf(EAGAIN, EWOULDBLOCK, ENOBUFS, ENOMEM)) {
            assertSame(DatagramSendError.WouldBlock, sendErrnoToError(code, 1.bytes, 1500.bytes), "errno $code")
        }
        assertIs<DatagramSendError.OsError>(sendErrnoToError(EIO, 1.bytes, 1500.bytes))
    }
}
