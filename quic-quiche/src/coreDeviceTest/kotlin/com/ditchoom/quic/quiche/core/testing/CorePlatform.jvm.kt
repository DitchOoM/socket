package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.io.Clocks
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.JcaPeerCertificateBackend
import com.ditchoom.quic.quiche.MigrationSimEnv
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.SimDraws
import com.ditchoom.quic.quiche.core.edge.TestCertificate
import com.ditchoom.quic.quiche.core.edge.coreCertPath
import com.ditchoom.quic.quiche.core.edge.coreTlsConfig
import com.ditchoom.quic.quiche.loadQuicheApi
import com.ditchoom.quic.quiche.tape.TapeBook
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.transport.NetworkPin
import com.ditchoom.udp.SocketAddressCodec
import com.ditchoom.udp.hostOsSockAddrLayout

// The platform calls the shared core suites (src/coreTest) make, on the JVM and on Android.

/** A test certificate, its key or a PKCS#12 store from the platform's test resources. */
internal fun testCertBytes(name: String): ByteArray = java.io.File(coreCertPath(name)).readBytes()

internal fun platformQuicheApi(): QuicheApi = TapeBook.api(loadQuicheApi())

internal fun platformTlsConfig(): QuicTlsConfig = coreTlsConfig()

/** What a hand-driven client/server pair takes from the platform: the shipped binding, the simulation fixtures' certificate, this OS's `sockaddr` layout. */
internal fun platformMigrationSimEnv(): MigrationSimEnv =
    MigrationSimEnv(
        api = loadQuicheApi(),
        certChainPath = coreCertPath(TestCertificate.Rsa2048.chain),
        privKeyPath = coreCertPath(TestCertificate.Rsa2048.key),
        codec = SocketAddressCodec(hostOsSockAddrLayout()),
        draws = SimDraws.Unseedable,
    )

/** The certificates this platform can mint. */
internal fun platformPeerCertificates(): PeerCertificateSupport =
    PeerCertificateSupport.Available(JcaPeerCertificateBackend, clocks = Clocks.System)

/** A pin handle: a network handle, as Android's pins. */
internal fun testPin(): NetworkPin = NetworkPin.Handle(1L)

/** What a socket's open throws on this platform when the host does not hold the address asked: the JDK's `BindException`. */
internal fun testBindFailure(message: String): Throwable = java.net.BindException(message)

/** What a socket's open throws on this platform when the connection fails. */
internal fun testIoFailure(message: String): Throwable = java.io.IOException(message)

internal fun currentThreadName(): String = Thread.currentThread().name

/** A new, empty directory, as an absolute path. */
internal fun scratchDirectory(tag: String): String =
    java.nio.file.Files
        .createTempDirectory(tag)
        .toFile()
        .absolutePath

/** Removes what [scratchDirectory] made, with its files. A row of a table that leaves one makes thousands a day on a developer's machine. */
internal fun removeScratchDirectory(dir: String) {
    java.io
        .File(dir)
        .deleteRecursively()
        .let { }
}

/** Every regular file directly in [dir], by name, with its text. */
internal fun filesByName(dir: String): Map<String, String> =
    java.io
        .File(dir)
        .listFiles { f -> f.isFile }
        .orEmpty()
        .associate { it.name to it.readText() }

/** The text of the file at [path]. */
internal fun readTestText(path: String): String = java.io.File(path).readText()

/** Writes [text] to the file at [path]. */
internal fun writeTestText(
    path: String,
    text: String,
) = java.io.File(path).writeText(text)

/** Runs [block] on a new platform thread named [name] and returns once it ended. */
internal fun runOnANewThread(
    name: String,
    block: () -> Unit,
) {
    val thread = Thread(block, name)
    thread.start()
    thread.join(THREAD_ENDS_WITHIN_MILLIS)
    if (thread.isAlive) throw AssertionError("$name did not end within $THREAD_ENDS_WITHIN_MILLIS ms")
}

private const val THREAD_ENDS_WITHIN_MILLIS = 10_000L

/** Whether the QUIC engine this JVM runs writes qlog, asked of the library: the shipped one does not, the diagnostic one does. */
internal fun qlogInThisBuild(): Boolean =
    !com.ditchoom.quic.quiche
        .loadQuicheApi()
        .qlogBuiltOut()

/**
 * Skips the calling test, loudly, when this build's engine has no qlog (the shipped library): it runs in `jvmDiagTest`, on
 * the diagnostic library. Returns true when qlog is here.
 */
internal fun requireQlog(test: String): Boolean {
    if (!qlogInThisBuild()) println("[SKIPPED] $test needs qlog: this engine is the shipped build, which has none (see jvmDiagTest)")
    org.junit.Assume.assumeTrue("$test needs qlog; the shipped engine has none (runs in jvmDiagTest)", qlogInThisBuild())
    return true
}
