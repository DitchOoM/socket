package com.ditchoom.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.io.testkit.contract.ByteInContract
import com.ditchoom.io.testkit.contract.ByteOutContract
import com.ditchoom.io.write
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The fake's link in memory moves bytes by the rules of every other sink and source, as the sockets it stands for. */
class FakeTcpConnectionBytesTests {
    @Test
    fun everyWriteLeavesItsBufferAtItsLimit() =
        runTest {
            val socket = FakeTcpConnection()
            assertEquals(ByteOutContract(socket).everyWriteLeavesItsBufferAtItsLimit(), socket.sentText())
        }

    @Test
    fun everyCopyMovesEachByteOnce() =
        runTest {
            val socket = FakeTcpConnection()
            assertEquals(ByteOutContract(socket).everyCopyMovesEachByteOnce(), socket.sentText())
        }

    @Test
    fun aWriteThatIsRefusedLeavesItsBufferAsItWas() =
        runTest {
            val socket = FakeTcpConnection()
            socket.closeWrite().fold({ }, { error("$it") })
            ByteOutContract(socket).aWriteThatIsRefusedLeavesItsBufferAsItWas()
        }

    /** Four bytes have left when the write is cancelled: the position says so, and the peer has those four. */
    @Test
    fun aWriteCancelledPartWayStopsBehindWhatWasSent() =
        runTest {
            val socket = FakeTcpConnection()
            socket.stallSends(afterBytes = 4.bytes)
            val bytes = BufferFactory.managed().allocate(10.bytes)
            bytes.writeText("0123456789")
            bytes.resetForRead()
            launch(start = CoroutineStart.UNDISPATCHED) { socket.write(bytes).fold({ }, { }) }.cancelAndJoin()
            assertEquals("0123", socket.sentText())
            assertEquals(4 to 10, bytes.position() to bytes.limit())
        }

    @Test
    fun whatAReadLeavesIsTheNextReads() =
        runTest {
            val text = "every chunk is another part of it ".repeat(40)
            val socket = FakeTcpConnection()
            for (chunk in text.chunked(101)) socket.enqueue(chunk)
            socket.finish()
            ByteInContract(socket).whatABlockLeavesIsTheNextReads(text)
        }
}
