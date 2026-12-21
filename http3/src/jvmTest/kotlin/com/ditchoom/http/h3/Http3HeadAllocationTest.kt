package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.testkit.evidence.PerfEvidence
import com.ditchoom.testkit.jit.settledRounds
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * What HTTP/3 allocates for one message head: the request head from its public fields to the encoded QPACK section, and the
 * response head from an encoded section to the public fields a response holds (then released, as `close()` does). The fields are
 * those of a typical call: a request of six regular fields, a response of six. The same measurement ran on the commit before the
 * shapes moved to `Fields` (f0b22d443), whose heads were `List<QpackHeaderField>` of Strings; the numbers are in the commit message.
 */
class Http3HeadAllocationTest {
    private val factory = BufferFactory.managed()
    private val pool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = factory)
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private val requestFields =
        fieldsOf(
            "user-agent" to "ditchoom-socket/5.0",
            "accept" to "application/json",
            "accept-encoding" to "gzip, br",
            "accept-language" to "en-US",
            "x-request-id" to "0123456789abcdef",
            "cookie" to "session=abcdef0123456789",
        )

    private val responseSection =
        run {
            val list =
                listOf(
                    QpackHeaderField(":status", "200"),
                    QpackHeaderField("content-type", "application/json"),
                    QpackHeaderField("content-length", "1024"),
                    QpackHeaderField("server", "ditchoom"),
                    QpackHeaderField("date", "Sun, 20 Dec 2026 10:00:00 GMT"),
                    QpackHeaderField("x-request-id", "0123456789abcdef"),
                    QpackHeaderField("cache-control", "no-store"),
                )
            val size = QpackFieldSectionCodec.wireSize(list, EncodeContext.Empty).min
            factory.allocate(size).also {
                QpackFieldSectionCodec.encode(it, list, EncodeContext.Empty)
                it.resetForRead()
            }
        }

    @Test
    fun aRequestHeadEncodesWithABoundedAllocation() {
        val bytes =
            measure {
                val fields =
                    ArrayList<QpackHeaderField>(4 + requestFields.size).also {
                        it.add(QpackHeaderField(":method", "GET"))
                        it.add(QpackHeaderField(":scheme", "https"))
                        it.add(QpackHeaderField(":authority", "example.test"))
                        it.add(QpackHeaderField(":path", "/item/1"))
                        requestFields.addQpackTo(it)
                    }
                val size = QpackFieldSectionCodec.wireSize(fields, EncodeContext.Empty).min
                val section = pool.allocate(size)
                QpackFieldSectionCodec.encode(section, fields, EncodeContext.Empty)
                section.resetForRead()
                section.freeIfNeeded()
            }
        report("requestHeadEncode", "bytes per request head encoded", bytes, MAX_REQUEST_HEAD_BYTES)
    }

    @Test
    fun aResponseHeadDecodesWithABoundedAllocation() {
        val bytes =
            measure {
                responseSection.position(0)
                val decoded = QpackFieldSectionCodec.decodeReceived(responseSection, pool, 64.bytes * 1024)
                val status = decoded.first { it.name == ":status" }.value.toInt()
                val held = fieldsOfSection(factory, decoded)
                check(status == 200 && held.size == 6)
                held.release()
            }
        report("responseHeadDecode", "bytes per response head decoded", bytes, MAX_RESPONSE_HEAD_BYTES)
    }

    private inline fun measure(work: () -> Unit): Double {
        repeat(WARM_UP) { work() }
        return settledRounds(ROUNDS) {
            val before = threads.getThreadAllocatedBytes(Thread.currentThread().threadId())
            repeat(MEASURED) { work() }
            (threads.getThreadAllocatedBytes(Thread.currentThread().threadId()) - before).toDouble() / MEASURED
        }.min()
    }

    private fun report(
        key: String,
        what: String,
        bytes: Double,
        max: Double,
    ) {
        println("[http3 head allocation] %.1f $what".format(bytes))
        PerfEvidence.record(Http3HeadAllocationTest::class.java, key, what, bytes, "bytes", max)
        assertTrue(bytes < max, "$what: %.1f".format(bytes))
    }

    private companion object {
        const val WARM_UP = 50_000
        const val MEASURED = 20_000
        const val ROUNDS = 5

        // A head builds Strings (the QPACK codec's field values) from the public fields' bytes, so the 0 B of the body paths does not
        // apply to it. These are the measured numbers (C2 1792 / 1192, C1 2192 / 2048) to one allocation unit over, not a loosened
        // bound; the commit before the shapes moved to Fields measured 696 / 928 (C2).
        const val MAX_REQUEST_HEAD_BYTES = 2_200.0
        const val MAX_RESPONSE_HEAD_BYTES = 2_056.0
    }
}
