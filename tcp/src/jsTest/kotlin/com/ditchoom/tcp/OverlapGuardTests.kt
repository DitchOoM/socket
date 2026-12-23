package com.ditchoom.tcp

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Edge case F10 (os-edge-case-catalogue 8): which hosts let a listener on a specific address sit over one on every address. Measured
 * on each system with Node: macOS and Windows 11 accept the overlap (the client then reaches the specific one), Linux refuses it.
 */
class OverlapGuardTests {
    @Test
    fun onlyLinuxRefusesAnOverlapInListenItself() {
        assertEquals(OverlapGuard.KernelRefuses, OverlapGuard.of("linux"))
        assertEquals(OverlapGuard.ProbeFirst, OverlapGuard.of("win32"))
        assertEquals(OverlapGuard.ProbeFirst, OverlapGuard.of("darwin"))
        assertEquals(OverlapGuard.ProbeFirst, OverlapGuard.of("freebsd"))
    }
}
