package com.ditchoom.quic.tuning

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class FlowWindowTests {
    @Test
    fun aSizeAboveZeroIsAWindow() {
        val made = FlowWindow.of(8.MiB)
        assertIs<FlowWindow.Made.Ok>(made)
        assertEquals(8.MiB, made.window.size)
    }

    @Test
    fun zeroIsRefusedWithoutAnException() {
        val made = FlowWindow.of(ByteCount.ZERO)
        assertIs<FlowWindow.Made.NotPositive>(made)
        assertEquals(ByteCount.ZERO, made.given)
    }

    @Test
    fun theDefaultCeilingsAreTheDocumentedSizes() {
        assertEquals(128.MiB, FlowControl.Default.maxConnectionWindow.size)
        assertEquals(64.MiB, FlowControl.Default.maxStreamWindow.size)
    }

    @Test
    fun aWindowSetOnTheLimitsIsKept() {
        val window = (FlowWindow.of(9_000_000.bytes) as FlowWindow.Made.Ok).window
        val limits = FlowControl.Default.withMaxStreamWindow(window).withMaxConnectionWindow(window)
        assertEquals(window, limits.maxStreamWindow)
        assertEquals(window, limits.maxConnectionWindow)
    }
}
