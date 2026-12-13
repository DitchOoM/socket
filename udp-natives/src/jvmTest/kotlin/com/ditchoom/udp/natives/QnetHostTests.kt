@file:OptIn(InternalQnetApi::class)

package com.ditchoom.udp.natives

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class QnetHostTests {
    @Test
    fun theLibraryIsOneFileOfItsOwnPerHost() {
        assertEquals("META-INF/native/linux-x64/libditchoom_qnet.so", QnetHost.LinuxX64.resource)
        assertEquals("META-INF/native/linux-arm64/libditchoom_qnet.so", QnetHost.LinuxArm64.resource)
        assertEquals("META-INF/native/macos-arm64/libditchoom_qnet.dylib", QnetHost.MacosArm64.resource)
        assertEquals("META-INF/native/macos-x64/libditchoom_qnet.dylib", QnetHost.MacosX64.resource)
    }

    @Test
    fun aJvmNamesItsHost() {
        assertEquals(QnetHost.LinuxX64, QnetHost.of("Linux", "amd64"))
        assertEquals(QnetHost.LinuxArm64, QnetHost.of("Linux", "aarch64"))
        assertEquals(QnetHost.MacosArm64, QnetHost.of("Mac OS X", "aarch64"))
        assertEquals(QnetHost.MacosX64, QnetHost.of("Mac OS X", "x86_64"))
    }

    @Test
    fun windowsHasNoQnetAndSaysSo() {
        val refusal = assertFailsWith<QnetLoadRefusal.NoQnetForHost> { QnetHost.of("Windows 11", "amd64") }
        assertEquals("Windows 11", refusal.osName)
    }

    @Test
    fun anAbiVersionThatIsNotTheBindingsIsRefusedWithBothNumbers() {
        QnetLibrary.checkAbi(QnetLibrary.ABI_VERSION)
        val refusal = assertFailsWith<QnetLoadRefusal.AbiMismatch> { QnetLibrary.checkAbi(QnetLibrary.ABI_VERSION + 1) }
        assertEquals(QnetLibrary.ABI_VERSION, refusal.expected)
        assertEquals(QnetLibrary.ABI_VERSION + 1, refusal.actual)
    }
}
