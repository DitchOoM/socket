@file:OptIn(ObsoleteWorkersApi::class, ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.address.InterfaceKind
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.CinteropQuicheApi
import com.ditchoom.quic.quiche.MigrationSimEnv
import com.ditchoom.quic.quiche.NativeTestFiles
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.SimDraws
import com.ditchoom.quic.quiche.tape.TapeBook
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.transport.NetworkPin
import com.ditchoom.udp.SocketAddressCodec
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker

// The platform calls the shared core suites (src/coreTest) make, on Kotlin/Native.

/** A test certificate, its key or a PKCS#12 store from the platform's test resources. */
internal fun testCertBytes(name: String): ByteArray = NativeTestFiles.readBytes(nativeCertPath(name))

internal fun platformQuicheApi(): QuicheApi = TapeBook.api(CinteropQuicheApi)

internal fun platformTlsConfig(): QuicTlsConfig = nativeCoreTls()

/** This target's C `sockaddr` layout, which Apple and Linux differ in. */
internal expect fun nativeSockAddrCodec(): SocketAddressCodec

/** What a hand-driven client/server pair takes from the platform: the linked binding, the test certificate, this OS's `sockaddr` layout. */
internal fun platformMigrationSimEnv(): MigrationSimEnv =
    MigrationSimEnv(
        api = CinteropQuicheApi,
        certChainPath = nativeCertPath("cert.crt"),
        privKeyPath = nativeCertPath("cert.key"),
        codec = nativeSockAddrCodec(),
        draws = SimDraws.Unseedable,
    )

/** The certificates this platform can mint: Apple and Linux have different backends. */
internal expect fun platformPeerCertificates(): PeerCertificateSupport

/** The server certificate the shared core suites serve: Apple and Linux find their test files differently. */
internal expect fun nativeCoreTls(): QuicTlsConfig

/** The path of a committed test certificate or key. */
internal expect fun nativeCertPath(name: String): String

/** A pin handle: Network.framework's cellular interface, which only Apple's connections honour. */
internal fun testPin(): NetworkPin = NetworkPin.Kind(InterfaceKind.Cellular)

/** What a socket's open throws when the host does not hold the address asked: native sockets name no more than the message. */
internal fun testBindFailure(message: String): Throwable = IllegalStateException(message)

/** What a socket's open throws when the connection fails. */
internal fun testIoFailure(message: String): Throwable = IllegalStateException(message)

internal fun currentThreadName(): String = Worker.current.name

/** A new, empty directory, as an absolute path. */
internal fun scratchDirectory(tag: String): String = NativeTestFiles.newDirectory(tag)

/** Removes what [scratchDirectory] made, with its files. */
internal fun removeScratchDirectory(dir: String) = NativeTestFiles.removeDirectory(dir)

/** Every regular file directly in [dir], by name, with its text. */
internal fun filesByName(dir: String): Map<String, String> = NativeTestFiles.filesIn(dir)

/** The text of the file at [path]. */
internal fun readTestText(path: String): String = NativeTestFiles.readText(path)

/** Writes [text] to the file at [path]. */
internal fun writeTestText(
    path: String,
    text: String,
) = NativeTestFiles.writeText(path, text)

/** Runs [block] on a new worker named [name] and returns once it ended. */
internal fun runOnANewThread(
    name: String,
    block: () -> Unit,
) {
    val worker = Worker.start(name = name)
    worker.execute(TransferMode.SAFE, { block }) { it() }.result
    worker.requestTermination().result
}

/** Whether the QUIC engine linked into this binary writes qlog, asked of the library: the shipped one does not. */
internal fun qlogInThisBuild(): Boolean =
    !com.ditchoom.quic.quiche.CinteropQuicheApi
        .qlogBuiltOut()

/**
 * Kotlin/Native has no test skip: a test that needs qlog says so on the console and returns false when this binary's engine
 * is the shipped build, which has none. Callers return at once on false. Returns true when qlog is here.
 */
internal fun requireQlog(test: String): Boolean {
    val here = qlogInThisBuild()
    if (!here) println("[SKIPPED] $test needs qlog: this engine is the shipped build, which has none")
    return here
}
