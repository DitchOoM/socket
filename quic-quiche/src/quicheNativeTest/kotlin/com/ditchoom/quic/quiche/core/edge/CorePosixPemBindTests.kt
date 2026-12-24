@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeBytes
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.session.QuicSessionTicketKeys
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import platform.posix.F_OK
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.access
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.stat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

private val realClock = RealClock(RealTime.LoopbackSocket)

/** The Apple and Linux PEM hand-off: regular files, mode 0600, present while the bind reads them and gone after it. */
class CorePosixPemBindTests {
    private fun pem(path: String): ReadBuffer {
        val file = fopen(path, "rb") ?: error("cannot open $path")
        val bytes = ArrayList<Byte>()
        val chunk = ByteArray(4096)
        try {
            while (true) {
                val got = chunk.usePinned { fread(it.addressOf(0), 1.convert(), chunk.size.convert(), file).toInt() }
                if (got <= 0) break
                for (i in 0 until got) bytes += chunk[i]
            }
        } finally {
            fclose(file)
        }
        val out = BufferPool.io.allocate(bytes.size.bytes)
        out.writeBytes(bytes.toByteArray())
        out.resetForRead()
        return out
    }

    private fun identity(): PemIdentity {
        val tls = platformTlsConfig()
        return PemIdentity(pem(tls.certChainPath), pem(tls.privKeyPath), QuicSessionTicketKeys.PerServer)
    }

    @Test
    fun theFilesAreOwnerOnlyWhileTheBindReadsThemAndDeletedAfterIt() =
        recordedBlocking {
            val seen = ArrayList<String>()
            identity().onFiles { files ->
                for (path in listOf(files.certChainPath, files.privKeyPath)) {
                    seen += path
                    memScoped {
                        val info = alloc<stat>()
                        assertEquals(0, stat(path, info.ptr), "stat($path)")
                        assertEquals(S_IFREG.toInt(), info.st_mode.toInt() and S_IFMT.toInt(), "$path is not a regular file")
                        assertEquals("600", (info.st_mode.toInt() and 0x1FF).toString(8), "mode of $path")
                        assertNotEquals(0L, info.st_size.toLong(), "$path is empty")
                    }
                }
            }
            assertEquals(2, seen.size, "the bind was handed the chain and the key")
            for (path in seen) assertNotEquals(0, access(path, F_OK), "$path survived the bind")
        }

    @Test
    fun theEntryServesFromInMemoryPem() =
        recordedBlocking {
            val served = serveOnTheCore(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), identity(), coreTestOptions, BufferPool.io)
            val serving = assertIs<QuicServe.Serving<CoreListener>>(served)
            try {
                val client = connectCore(realClock, serving.value.port.number, loops = realClock.loops)
                client.connection.close(QuicError.NoError)
            } finally {
                serving.value.closeAll()
            }
        }
}
