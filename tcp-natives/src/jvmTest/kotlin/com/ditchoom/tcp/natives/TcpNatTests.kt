@file:OptIn(InternalTcpNatApi::class)

package com.ditchoom.tcp.natives

import org.junit.Assume.assumeTrue
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class TcpNatTests {
    /** A connected loopback pair; the peer never reads unless [readerOn] says. */
    private inline fun <T> pair(block: (client: SocketChannel, peer: SocketChannel) -> T): T {
        ServerSocketChannel.open().use { server ->
            server.bind(InetSocketAddress("127.0.0.1", 0))
            SocketChannel.open(InetSocketAddress("127.0.0.1", (server.localAddress as InetSocketAddress).port)).use { client ->
                server.accept().use { peer ->
                    client.configureBlocking(false)
                    return block(client, peer)
                }
            }
        }
    }

    /** The kernel tests run where the loader's host table has a library; [aHostWithNoLibraryIsRefusedByTheLoaderByName] covers the rest. */
    // swallowed-cause-ok: the failure is the answer: no native library is built for this host
    private fun requireBuiltHost() = assumeTrue("tcpnat is not built for this host", runCatching { TcpNatHost.ofThisJvm() }.isSuccess)

    private fun bindings(): List<TcpNat> =
        buildList {
            requireBuiltHost()
            add(TcpNatLibrary.jni())
            if (Runtime.version().feature() >= 21) add(TcpNatLibrary.open())
        }

    @Test
    fun strerrorWritesTheLibcsTextIntoADirectBufferOnEveryBinding() {
        for (nat in bindings()) {
            val into = ByteBuffer.allocateDirect(256)
            val length = nat.strerror(2, into) // ENOENT: 2 on Linux and Darwin
            assertTrue(length > 0, "${nat.backend}: $length")
            into.limit(length)
            val text = Charsets.UTF_8.decode(into).toString()
            assertTrue(text.isNotEmpty() && !text.contains('\u0000'), "${nat.backend}: $text")
            // A buffer too small for the text answers a refusal (XSI ERANGE: negative) or a truncated text, never past its end.
            val cut = nat.strerror(2, ByteBuffer.allocateDirect(4))
            assertTrue(cut < 4, "${nat.backend}: small buffer answered $cut")
        }
    }

    @Test
    fun theRuntimePicksTheBindingItsJdkHas() {
        requireBuiltHost()
        val expected = if (Runtime.version().feature() >= 21) TcpNat.Backend.Ffm else TcpNat.Backend.Jni
        assertEquals(expected, TcpNatLibrary.open().backend)
    }

    @Test
    fun aChannelsDescriptorIsFoundWithNoJvmFlag() {
        pair { client, peer ->
            for (nat in bindings()) {
                assertTrue(nat.fdOf(client) > 2, "${nat.backend}: ${nat.fdOf(client)}")
                assertNotEquals(nat.fdOf(client), nat.fdOf(peer))
            }
            assertEquals(-1, TcpNatLibrary.jni().fdOf("not a channel"))
        }
    }

    @Test
    fun theUnsentLimitIsSetAndReadBack() {
        pair { client, _ ->
            for (nat in bindings()) {
                val fd = nat.fdOf(client)
                assertEquals(0, nat.setUnsentLowat(fd, 96 * 1024), "${nat.backend}")
                assertEquals(96L * 1024, nat.unsentLowat(fd), "${nat.backend}")
            }
        }
    }

    @Test
    fun aDescriptorThatIsNotOursIsRefusedWithANegativeCode() {
        for (nat in bindings()) {
            assertTrue(nat.setUnsentLowat(-1, 1024) < 0)
            assertTrue(nat.unsent(-1) < 0)
        }
    }

    @Test
    fun theUnsentBytesGrowWithWhatAPeerThatNeverReadsLeavesQueued() {
        for (nat in bindings()) {
            pair { client, _ ->
                val fd = nat.fdOf(client)
                assertEquals(0L, nat.unsent(fd), "${nat.backend}: nothing written")
                // Written until the kernel takes no more: the queue it holds is one the call can see, and when the limit is
                // the kernel's own (Linux) it is at most that limit and a segment.
                nat.setUnsentLowat(fd, 128 * 1024)
                val chunk = ByteBuffer.allocateDirect(64 * 1024)
                var total = 0L
                while (total < 64L * 1024 * 1024) {
                    chunk.clear()
                    val n = client.write(chunk)
                    if (n <= 0) break
                    total += n
                }
                val unsent = nat.unsent(fd)
                val linux = System.getProperty("os.name").startsWith("Linux")
                // Linux counts what its send queue holds beyond what was sent; Darwin's is what is queued beyond the path's window
                // (cwnd or the peer's), which a loopback peer's large window may cover whole: there the call must answer, not be positive.
                assertTrue(total > 0 && (unsent > 0 || !linux) && unsent >= 0, "${nat.backend}: wrote $total, unsent $unsent")
                assertTrue(unsent <= total, "${nat.backend}: wrote $total, unsent $unsent")
                if (linux) {
                    assertTrue(unsent <= 128 * 1024 + 64 * 1024, "the kernel stopped the write at the limit: unsent $unsent")
                }
            }
        }
    }

    @Test
    fun theRoundTripIsKnownOnceTheConnectionHasCarriedBytes() {
        pair { client, peer ->
            for (nat in bindings()) {
                val fd = nat.fdOf(client)
                assertTrue(nat.roundTripNanos(fd) >= 0)
                assertEquals(0L, nat.roundTripNanos(-1))
            }
            peer.close()
        }
    }

    @Test
    fun theHostNamesItsArtifact() {
        assertEquals("tcp-natives-macos-arm64", TcpNatHost.MacosArm64.artifact)
        assertEquals("META-INF/native/linux-x64/libditchoom_tcpnat.so", TcpNatHost.LinuxX64.resource)
        assertEquals(TcpNatHost.LinuxArm64, TcpNatHost.of("Linux", "aarch64"))
        val refusal = assertFailsWith<TcpNatLoadRefusal.NoLibraryForHost> { TcpNatHost.of("Windows 11", "amd64") }
        assertEquals("Windows 11", refusal.osName)
    }

    @Test
    fun aHostWithNoLibraryIsRefusedByTheLoaderByName() {
        val host = runCatching { TcpNatHost.ofThisJvm() }
        if (host.isSuccess) {
            assertTrue(host.getOrThrow().resource.contains(host.getOrThrow().directory))
        } else {
            val refusal = assertFailsWith<TcpNatLoadRefusal.NoLibraryForHost> { TcpNatLibrary.open() }
            assertEquals(System.getProperty("os.name"), refusal.osName)
            assertEquals(null, refusal.artifact)
        }
    }

    @Test
    fun anAbiVersionThatIsNotTheBindingsIsRefusedWithBothNumbers() {
        TcpNatLibrary.checkAbi(TcpNatLibrary.ABI_VERSION)
        val refusal = assertFailsWith<TcpNatLoadRefusal.AbiMismatch> { TcpNatLibrary.checkAbi(TcpNatLibrary.ABI_VERSION + 1) }
        assertEquals(TcpNatLibrary.ABI_VERSION + 1, refusal.actual)
    }

    @Test
    fun aMissingHostArtifactIsRefusedNamingTheArtifact() {
        val refusal = TcpNatLoadRefusal.LibraryAbsent(TcpNatHost.LinuxX64, TcpNatHost.LinuxX64.resource)
        assertEquals("tcp-natives-linux-x64", refusal.artifact)
        assertTrue("tcp-natives-linux-x64" in refusal.message.orEmpty())
    }

    @Test
    fun aLibraryThatLacksAnExportIsRefusedNamingIt() {
        requireBuiltHost()
        if (Runtime.version().feature() < 21) return
        val refusal =
            assertFailsWith<TcpNatLoadRefusal.MissingSymbol> {
                Class
                    .forName("com.ditchoom.tcp.natives.FfmTcpNat")
                    .getMethod("checkExports", List::class.java, kotlin.jvm.functions.Function1::class.java)
                    .let { m ->
                        val ffm = Class.forName("com.ditchoom.tcp.natives.FfmTcpNat").getField("INSTANCE").get(null)
                        try {
                            m.invoke(ffm, listOf("tn_unsent", "tn_no_such"), { _: String -> java.util.Optional.empty<Any>() })
                        } catch (e: java.lang.reflect.InvocationTargetException) {
                            throw e.targetException
                        }
                    }
            }
        assertTrue("tn_unsent" in refusal.missing && "tn_no_such" in refusal.missing)
    }
}
