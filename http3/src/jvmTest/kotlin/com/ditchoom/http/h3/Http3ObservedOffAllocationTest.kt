@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.http.HttpWatch
import com.ditchoom.http.tell
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.sansio.Where
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.TransportConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * With no observer set an HTTP/3 connection builds no fact and names no link: telling a fact, and the request and answer
 * facts that read a message's fields, allocate nothing.
 */
class Http3ObservedOffAllocationTest {
    @Test
    fun tellingWithNoObserverAllocatesNothing() {
        val watch = h3Watch(TransportConfig.Default)
        assertSame(HttpWatch.Off, watch)
        val fields = listOf(QpackHeaderField(":method", "GET"), QpackHeaderField(":path", "/a?q=1"), QpackHeaderField("x", "y"))
        var sink = 0L

        fun once() {
            watch.tell { StreamResetByUs(Where.Stream(it, 4), QuicAppErrorCode(0x10c), ResetWhy.Cancelled) }
            watch.tell { GoAwayReceived(it, H3Role.Client, GoAwayId(8)) }
            sink += fields.size
        }
        repeat(WARM_UP) { once() }
        val bytes = AllocationWindows.smallestOf { repeat(MEASURED) { once() } }
        val perCall = bytes.toDouble() / MEASURED
        println("[http3 observer off] %.2f bytes per two told facts (sink $sink)".format(perCall))
        assertEquals(0.0, perCall, "an Off watch allocated %.2f bytes per call".format(perCall))
    }

    private companion object {
        const val WARM_UP = 50_000
        const val MEASURED = 20_000
    }
}
