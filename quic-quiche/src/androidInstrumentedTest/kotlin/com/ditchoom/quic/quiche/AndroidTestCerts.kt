package com.ditchoom.quic.quiche

import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import java.io.File

/**
 * Shared support for the in-process Android QUIC server-role tests
 * ([AndroidQuicLoopbackTests], [AndroidQuicPassiveMigrationTests]).
 *
 * Some tests hand quiche's own file loading a path, and on Android the bundled resources live inside the test APK, not on
 * disk. So the bundled `certs/cert.crt` + `certs/cert.key` (from `src/androidInstrumentedTest/resources/certs/`) are copied
 * into the instrumentation cache dir.
 */
internal object AndroidTestCerts {
    private val cacheDir: File by lazy {
        InstrumentationRegistry.getInstrumentation().context.cacheDir
    }

    /** Extract bundled `certs/[name]` to a real file and return its absolute path. */
    fun path(name: String): String {
        val out = File(cacheDir, name).apply { parentFile?.mkdirs() }
        val cl = AndroidTestCerts::class.java.classLoader ?: error("no classloader")
        val resource = "certs/$name"
        val input =
            cl.getResourceAsStream(resource)
                ?: error("Bundled test cert not found on classpath: $resource")
        input.use { src -> out.outputStream().use { dst -> src.copyTo(dst) } }
        return out.absolutePath
    }

    val tlsConfig: QuicTlsConfig
        get() = QuicTlsConfig.of(pemIdentity(pathOf(path("cert.crt")), pathOf(path("cert.key"))))

    /** A TLS identity from a named W3C-constraint fixture (`pinned`, `pinned-expired`, …). */
    fun tlsConfigFor(name: String): QuicTlsConfig = QuicTlsConfig.of(pemIdentity(pathOf(path("$name.crt")), pathOf(path("$name.key"))))
}
