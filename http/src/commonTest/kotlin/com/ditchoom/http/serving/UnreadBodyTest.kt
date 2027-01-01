package com.ditchoom.http.serving

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.bytes
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.client.contract.UnreadUpload
import com.ditchoom.http.h2.H2ServerSettings
import com.ditchoom.http.testkit.HeldContent
import com.ditchoom.io.readAll
import com.ditchoom.outcome.getOrElse
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [com.ditchoom.http.server.ServerLimits.unreadBody] bounds what waits for the handler and never what a request may bring: HTTP/1.1 and HTTP/2, over a network
 * in virtual time. That a handler which reads nothing stops its client, and that it goes on after, is `HeldContentContract`'s.
 */
class UnreadBodyTest {
    private val versions = listOf(HttpVersion.Http11, HttpVersion.Http2)

    private suspend fun TestScope.offered(
        rig: UnreadUpload,
        content: ByteCount,
    ): HeldContent = rig.offer(content, 16.KiB).also { assertEquals(content, it.read, "${rig.version}: all of it comes") }

    @Test
    fun aBodyOfManyBoundsIsReadInOneRead() =
        runTest {
            for (version in versions) {
                val whole =
                    UnreadUpload(
                        version,
                        this,
                        64.KiB,
                    ) { readAll(1024.KiB) { it.size.inWholeBytes }.getOrElse { throw AssertionError("$it") } }
                offered(whole, 640.KiB).let { }
            }
        }

    @Test
    fun theSmallestBoundIsSlowAndGoesOn() =
        runTest {
            for (version in versions) offered(UnreadUpload(version, this, 1.KiB), 64.KiB).let { }
        }

    /** The connection's window opens with the stream's: nothing the app asked for is cut without a word. */
    @Test
    fun aBoundAboveHttp2sConnectionWindowIsTheConnectionsToo() =
        runTest {
            val small = H2ServerSettings.Default.withConnectionWindow(65_535.bytes)
            val came = offered(UnreadUpload(HttpVersion.Http2, this, 512.KiB, http2 = small), 2048.KiB)
            assertTrue(came.taken >= 512.KiB, "${came.taken} came of a handler's 512 KiB")
        }

    @Test
    fun theBytesTheAppsOwnConfigHoldsComeFirst() =
        runTest {
            val rig = UnreadUpload(HttpVersion.Http11, this, 16.KiB, own = { it.withHeldBytes(512.KiB) })
            val came = offered(rig, 2048.KiB)
            assertTrue(came.taken >= 256.KiB, "${came.taken} came to a server told to hold 512 KiB")
        }
}
