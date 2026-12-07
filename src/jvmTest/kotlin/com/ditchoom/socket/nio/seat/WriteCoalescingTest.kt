package com.ditchoom.socket.nio.seat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WriteCoalescingTest {
    @Test
    fun windowsAndMacTakeTheTurn() {
        assertEquals(WriteCoalescing.Turn, WriteCoalescing.defaultFor("Windows 11"))
        assertEquals(WriteCoalescing.Turn, WriteCoalescing.defaultFor("Windows Server 2022"))
        assertEquals(WriteCoalescing.Turn, WriteCoalescing.defaultFor("Mac OS X"))
    }

    @Test
    fun linuxAndroidAndUnknownWriteAtOnce() {
        assertEquals(WriteCoalescing.Immediate, WriteCoalescing.defaultFor("Linux"))
        assertEquals(WriteCoalescing.Immediate, WriteCoalescing.defaultFor("FreeBSD"))
        assertEquals(WriteCoalescing.Immediate, WriteCoalescing.defaultFor(""))
    }

    @Test
    fun thePropertyNamesTheMode() {
        assertEquals(WriteCoalescing.Turn, WriteCoalescing.named("turn"))
        assertEquals(WriteCoalescing.Immediate, WriteCoalescing.named("immediate"))
        assertFailsWith<IllegalArgumentException> { WriteCoalescing.named("on") }
    }
}
