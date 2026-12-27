@file:OptIn(ExperimentalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicOptions
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.webtransport.WebTransportOptions
import kotlin.test.Test
import kotlin.test.assertEquals

class WebTransportPinsTests {
    private fun hash(of: String) = CertificateHash.sha256(of.repeat(32).toReadBuffer()).getOrElse { error("$it") }

    /** The session's hashes took the place of the connection's, and a server the connection had pinned was refused. */
    @Test
    fun theHashesOfTheConnectionAndOfTheSessionAreBothPinned() {
        val quic = QuicOptions.Default.withServerCertificateHashes(listOf(hash("a"), hash("b")))
        val session = WebTransportOptions.Default.withServerCertificateHashes(listOf(hash("b"), hash("c")))
        assertEquals(listOf(hash("a"), hash("b"), hash("c")), session.on(quic).serverCertificateHashes)
        assertEquals(quic, WebTransportOptions.Default.on(quic))
    }
}
