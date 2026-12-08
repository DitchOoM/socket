@file:OptIn(ObsoleteWorkersApi::class, ExperimentalForeignApi::class)

package com.ditchoom.socket.quic.core.testing

import com.ditchoom.socket.quic.CinteropQuicheApi
import com.ditchoom.socket.quic.NativeTestFiles
import com.ditchoom.socket.quic.QuicTlsConfig
import com.ditchoom.socket.quic.QuicheApi
import com.ditchoom.socket.quic.trust.PeerCertificateSupport
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker

// The platform calls the shared core suites (src/coreTest) make, on Kotlin/Native.

internal fun platformQuicheApi(): QuicheApi = CinteropQuicheApi

internal fun platformTlsConfig(): QuicTlsConfig = nativeCoreTls()

/** The certificates this platform can mint: Apple and Linux have different backends. */
internal expect fun platformPeerCertificates(): PeerCertificateSupport

/** The server certificate the shared core suites serve: Apple and Linux find their test files differently. */
internal expect fun nativeCoreTls(): QuicTlsConfig

internal fun currentThreadName(): String = Worker.current.name

/** A new, empty directory, as an absolute path. */
internal fun scratchDirectory(tag: String): String = NativeTestFiles.newDirectory(tag)

/** Every regular file directly in [dir], by name, with its text. */
internal fun filesByName(dir: String): Map<String, String> = NativeTestFiles.filesIn(dir)

/** Runs [block] on a new worker named [name] and returns once it ended. */
internal fun runOnANewThread(
    name: String,
    block: () -> Unit,
) {
    val worker = Worker.start(name = name)
    worker.execute(TransferMode.SAFE, { block }) { it() }.result
    worker.requestTermination().result
}
