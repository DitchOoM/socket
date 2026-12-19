package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.readBytes
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.quiche.assertOwnerOnly
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.demux.loopbackV4
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.session.QuicSessionTicketKeys
import com.ditchoom.testkit.flight.recordedBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A server whose certificate chain and key are PEM held in memory binds through files only it can read: they exist while
 * the bind loads them and are deleted as soon as the bind returns.
 */
class CorePemBindTests {
    private fun pem(path: String): ReadBuffer {
        val bytes = File(path).readBytes()
        val out = BufferFactory.Default.allocate(bytes.size.bytes)
        out.writeBytes(bytes)
        out.resetForRead()
        return out
    }

    private fun identity(): PemIdentity {
        val tls = platformTlsConfig()
        return PemIdentity(pem(tls.certChainPath), pem(tls.privKeyPath), QuicSessionTicketKeys.PerServer)
    }

    /** The files this process's PEM hand-off leaves in the temp directory. */
    private fun leftovers(): List<String> =
        File(System.getProperty("java.io.tmpdir"))
            .list { _, name -> name.startsWith("ditchoom-peer-") }
            .orEmpty()
            .toList()

    @Test
    fun aServerBoundFromInMemoryPemServesAndItsFilesAreOwnerOnlyUntilTheBindReturns() =
        recordedBlocking {
            val before = leftovers()
            val seen = ArrayList<File>()
            val server =
                identity().onFiles { files ->
                    for (path in listOf(files.certChainPath, files.privKeyPath)) {
                        val file = File(path)
                        seen += file
                        assertTrue(file.isFile && file.length() > 0, "$path is a regular, non-empty file while the bind reads it")
                        assertOwnerOnly(file)
                    }
                    coreServe(
                        mismatch = MismatchResponse.Fail,
                        bind = loopbackV4(),
                        tls = files,
                        options = coreTestOptions,
                        factory = leakedMemory(),
                        api = platformQuicheApi(),
                        readPolicy = Deadline.Within(10.seconds),
                        writePolicy = Deadline.Within(10.seconds),
                        stack = testNetStack,
                    )
                }
            try {
                assertEquals(2, seen.size, "the bind was handed the chain and the key")
                for (file in seen) assertFalse(file.exists(), "${file.path} survived the bind")
                assertEquals(before, leftovers(), "the hand-off left nothing in the temp directory")
                val client = connectCore(server.port)
                client.connection.close(QuicError.NoError)
            } finally {
                server.close()
            }
        }

    @Test
    fun theEntryServesFromInMemoryPemAndLeavesNoFileBehind() =
        recordedBlocking {
            val before = leftovers()
            val served = serveOnTheCore(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), identity(), coreTestOptions, BufferPool.io)
            val serving = assertIs<QuicServe.Serving<CoreListener>>(served)
            try {
                assertEquals(before, leftovers(), "the bind deleted its files")
                val client = connectCore(serving.value.port.number)
                client.connection.close(QuicError.NoError)
            } finally {
                serving.value.closeAll()
            }
        }
}
