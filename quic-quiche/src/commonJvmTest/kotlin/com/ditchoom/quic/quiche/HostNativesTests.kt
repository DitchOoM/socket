package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicRefusedException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class HostNativesTests {
    @Test
    fun aHostIsNamedAsItsJvmsNameIt() {
        assertEquals(HostNatives.LinuxX64, HostNatives.of("Linux", "amd64"))
        assertEquals(HostNatives.LinuxArm64, HostNatives.of("Linux", "aarch64"))
        assertEquals(HostNatives.MacosX64, HostNatives.of("Mac OS X", "x86_64"))
        assertEquals(HostNatives.MacosArm64, HostNatives.of("Mac OS X", "aarch64"))
        assertEquals(HostNatives.WindowsX64, HostNatives.of("Windows Server 2025", "amd64"))
    }

    @Test
    fun aHostQuicheIsNotBuiltForHasNoQuic() {
        for ((os, arch) in listOf("Windows 11" to "aarch64", "Linux" to "riscv64", "Linux" to "x86", "FreeBSD" to "amd64")) {
            val refused = assertFailsWith<QuicRefusedException>("$os $arch") { HostNatives.of(os, arch) }
            assertEquals<QuicRefusal>(QuicRefusal.Platform.NoQuic, refused.refusal)
        }
    }

    @Test
    fun windowsHasOneLibrary() {
        assertEquals("META-INF/native/windows-x64/quiche_jni.dll", HostNatives.WindowsX64.engine)
        assertEquals(HostNatives.WindowsX64.engine, HostNatives.WindowsX64.shim)
        assertEquals("META-INF/native/linux-arm64/libquiche.so", HostNatives.LinuxArm64.engine)
        assertEquals("META-INF/native/macos-x64/libquiche_jni.dylib", HostNatives.MacosX64.shim)
    }

    @Test
    fun qnetIsALibraryOfItsOwnBesideQuicheOnEveryHostThatHasOne() {
        assertEquals("META-INF/native/linux-x64/libditchoom_qnet.so", HostNatives.LinuxX64.qnet)
        assertEquals("META-INF/native/linux-arm64/libditchoom_qnet.so", HostNatives.LinuxArm64.qnet)
        assertEquals("META-INF/native/macos-arm64/libditchoom_qnet.dylib", HostNatives.MacosArm64.qnet)
        assertEquals("META-INF/native/macos-x64/libditchoom_qnet.dylib", HostNatives.MacosX64.qnet)
        for (host in HostNatives.entries) {
            assertNotEquals(host.shim, host.qnet)
            assertNotEquals(host.engine, host.qnet)
        }
    }
}
