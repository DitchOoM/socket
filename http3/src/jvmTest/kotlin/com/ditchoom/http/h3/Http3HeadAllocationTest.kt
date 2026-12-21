package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.testkit.evidence.PerfEvidence
import com.ditchoom.testshared.AllocationWindows
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * What HTTP/3 allocates for one message head: the request head from its public fields to the encoded QPACK section, read as bytes, and the
 * response head from an encoded section to the public fields a response holds (then released, as `close()` does). The fields are
 * those of a typical call: a request of six regular fields, a response of six. The same measurement ran on the commit before the
 * shapes moved to `Fields` (f0b22d443), whose heads were `List<QpackHeaderField>` of Strings; the numbers are in the commit message.
 */
class Http3HeadAllocationTest {
    private val factory = BufferFactory.managed()
    private val pool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = factory)

    private val decoder = QpackDecoder(0)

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
                val head =
                    ArrayList<QpackHeaderField>(4).also {
                        it.add(QpackHeaderField(":method", "GET"))
                        it.add(QpackHeaderField(":scheme", "https"))
                        it.add(QpackHeaderField(":authority", "example.test"))
                        it.add(QpackHeaderField(":path", "/item/1"))
                    }
                Http3MessageRules.checkSendable(head, requestFields, request = true)
                val size = QpackFieldSectionCodec.wireSizeOf(head, requestFields)
                val section = pool.allocate(size.bytes)
                QpackFieldSectionCodec.encodeWith(section, head, requestFields)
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
                val read = decoder.read(responseSection, pool, factory) as QpackSectionRead.Fields
                val section = read.section
                val status = section.pseudoValue(":status", { it.toInt() }, { -1 })
                check(status == 200 && section.fields.size == 6)
                section.release()
            }
        report("responseHeadDecode", "bytes per response head decoded", bytes, MAX_RESPONSE_HEAD_BYTES)
    }

    private inline fun measure(work: () -> Unit): Double {
        repeat(WARM_UP) { work() }
        return AllocationWindows.smallestOf { repeat(MEASURED) { work() } }.toDouble() / MEASURED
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

        // The bounds are the measured numbers to one allocation unit (8 B) over, per lane (C1 when the JVM runs with -XX:TieredStopAtLevel=1):
        // the request head's 184 B are its pseudo-header list (four fields and the list) and the pooled buffer's wrapper; the fields
        // read as bytes make none. The response head's 672 B (C2) / 704 B (C1) are the section's own objects: the builder, the
        // pseudo-header list, the names and spans arrays, the arena and its wrapper, the held fields and the literal name's String; no String is
        // made of a value (the decode copies octets straight into the arena). The same decode into Strings first measured 1176 / 2032.
        // The commit before the shapes moved to Fields measured 696 / 928 (C2); the shapes alone 1792 / 1192 (C2), 2192 / 2048 (C1).
        private val onlyC1 = ManagementFactory.getRuntimeMXBean().inputArguments.any { it == "-XX:TieredStopAtLevel=1" }
        val MAX_REQUEST_HEAD_BYTES = 192.0
        val MAX_RESPONSE_HEAD_BYTES = if (onlyC1) 712.0 else 680.0
    }
}
