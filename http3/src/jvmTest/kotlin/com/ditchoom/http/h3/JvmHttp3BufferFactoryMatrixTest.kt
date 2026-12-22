package com.ditchoom.http.h3

import com.ditchoom.quic.QuicTlsConfig

class JvmHttp3BufferFactoryMatrixTest : Http3BufferFactoryMatrixSuite() {
    private fun certPath(name: String): String {
        val url =
            this::class.java.classLoader.getResource("certs/$name")
                ?: error("Test cert not found: certs/$name")
        return java.io.File(url.toURI()).absolutePath
    }

    override fun testTlsConfig() = QuicTlsConfig.of(certPath("cert.crt"), certPath("cert.key"))
}
