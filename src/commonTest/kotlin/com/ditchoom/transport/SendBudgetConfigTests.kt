@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.KiB
import com.ditchoom.io.chunk.SendBudget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

/** The send budget is a knob of the one injected [TransportConfig]: measured defaults, changed by `withSendBudget`. */
class SendBudgetConfigTests {
    @Test
    fun theDefaultIsTheMeasuredBudget() {
        assertEquals(SendBudget.Default, TransportConfig.Default.sendBudget)
        assertEquals(256 * 1024, TransportConfig.Default.sendBudget.highBytes)
        assertEquals(64 * 1024, TransportConfig.Default.sendBudget.lowBytes)
    }

    @Test
    fun aChangedBudgetIsKeptAndShowsInEquality() {
        val config = TransportConfig.Default.withSendBudget(high = 512.KiB, low = 128.KiB)
        assertEquals(512 * 1024, config.sendBudget.highBytes)
        assertEquals(128 * 1024, config.sendBudget.lowBytes)
        assertEquals(SendBudget.RUN_BYTES, config.sendBudget.runBytes)
        assertNotEquals(TransportConfig.Default, config)
        assertEquals(config, TransportConfig.Default.withSendBudget(high = 512.KiB, low = 128.KiB))
    }

    @Test
    fun aBudgetThatCannotWorkIsRefused() {
        assertFailsWith<IllegalArgumentException> { TransportConfig.Default.withSendBudget(high = 64.KiB, low = 64.KiB) }
        assertFailsWith<IllegalArgumentException> { TransportConfig.Default.withSendBudget(high = 8.KiB, low = 1.KiB) }
    }
}
