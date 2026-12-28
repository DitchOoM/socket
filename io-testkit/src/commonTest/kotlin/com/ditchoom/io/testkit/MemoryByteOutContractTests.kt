package com.ditchoom.io.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.io.testkit.contract.ByteInContract
import com.ditchoom.io.testkit.contract.ByteOutContract
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The sink and the source other tests script are what they stand for: by the rules of every [com.ditchoom.io.ByteOut] and [com.ditchoom.io.ByteIn]. */
class MemoryByteOutContractTests {
    @Test
    fun everyWriteLeavesItsBufferAtItsLimit() =
        runTest {
            val out = MemoryByteOut()
            assertEquals(ByteOutContract(out).everyWriteLeavesItsBufferAtItsLimit(), out.text)
        }

    @Test
    fun everyCopyMovesEachByteOnce() =
        runTest {
            val out = MemoryByteOut()
            assertEquals(ByteOutContract(out).everyCopyMovesEachByteOnce(), out.text)
        }

    @Test
    fun aWriteThatIsRefusedLeavesItsBufferAsItWas() =
        runTest {
            val out = MemoryByteOut()
            out.breaksAfter(0.bytes, End.WeClosed(EndCode.None))
            ByteOutContract(out).aWriteThatIsRefusedLeavesItsBufferAsItWas()
        }

    /** The position after a write that failed part way is where the bytes nobody took begin. */
    @Test
    fun aWriteThatFailedPartWayStopsBehindWhatWasTaken() =
        runTest {
            val out = MemoryByteOut()
            out.breaksAfter(4.bytes, End.WeClosed(EndCode.None))
            val bytes = BufferFactory.managed().allocate(10.bytes)
            bytes.writeText("0123456789")
            bytes.resetForRead()
            out.write(bytes).fold({ error("it went") }, { })
            assertEquals("0123", out.text)
            assertEquals(4 to 10, bytes.position() to bytes.limit())
        }

    @Test
    fun whatAReadLeavesIsTheNextReads() =
        runTest {
            val text = "every chunk is another part of it ".repeat(40)
            val from = MemoryByteIn()
            for (chunk in text.chunked(101)) from.sends(chunk)
            from.finish()
            ByteInContract(from).whatABlockLeavesIsTheNextReads(text)
        }
}
