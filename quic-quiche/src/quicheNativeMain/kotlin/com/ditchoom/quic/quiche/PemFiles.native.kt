@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.quic.PeerCertificateBackend
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.forEach
import com.ditchoom.quic.quiche.core.edge.OnSetupLane
import com.ditchoom.quic.quiche.core.ready.SetupLaneProof
import com.ditchoom.quic.trust.PeerCertificateException
import com.ditchoom.quic.trust.PeerCertificateFailure
import com.ditchoom.transport.PlatformDetail
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.toKString
import kotlinx.cinterop.toLong
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import platform.posix.EINTR
import platform.posix.close
import platform.posix.errno
import platform.posix.getenv
import platform.posix.mkstemp
import platform.posix.unlink
import platform.posix.write

/**
 * [PeerCertificateBackend.withPemFiles] for Apple and Linux: `mkstemp` files (mode 0600) under `$TMPDIR`
 * (the per-app temp directory on iOS, where `/tmp` is not writable), falling back to `/tmp`, unlinked when
 * [block] returns.
 */
internal suspend fun <R> withPosixPemFiles(
    certificatePem: ReadBuffer,
    privateKeyPem: ReadBuffer,
    block: suspend (QuicTlsConfig) -> R,
): R {
    // The files are written and removed on the setup lane, never on the caller's thread, which may be a main thread.
    // Each file is recorded as the lane creates it, where the lane removes it: a write that fails, or a caller cancelled
    // while the lane writes, whose resume is discarded, still removes every file that was made.
    val written = WrittenPemFiles()
    try {
        val tls =
            OnSetupLane.run {
                val certificate = written.write(this, "ditchoom-peer-cert", certificatePem)
                val key = written.write(this, "ditchoom-peer-key", privateKeyPem)
                QuicTlsConfig(certChainPath = certificate, privKeyPath = key)
            }
        return block(tls)
    } finally {
        withContext(NonCancellable) { OnSetupLane.run { written.removeAll(this) } }
    }
}

/** The PEM files one call made, touched only on the setup lane: each is recorded as `mkstemp` makes it, before any write. */
private class WrittenPemFiles {
    private val paths = ArrayList<String>(2)

    fun write(
        lane: SetupLaneProof,
        prefix: String,
        content: ReadBuffer,
    ): String {
        val made = lane.createOwnerOnlyTempFile(prefix).also { paths += it.path }
        lane.writeAndClose(made, content)
        return made.path
    }

    fun removeAll(lane: SetupLaneProof) = paths.forEach { lane.removeTempFile(it) }
}

/** A file `mkstemp` made at [path], open as [fd]. */
private class MadeFile(
    val fd: Int,
    val path: String,
)

/** Unlinks [path]; only the setup lane touches the PEM files. */
private fun SetupLaneProof.removeTempFile(path: String) {
    unlink(path)
}

private fun SetupLaneProof.createOwnerOnlyTempFile(prefix: String): MadeFile =
    memScoped {
        val dir = getenv("TMPDIR")?.toKString()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: "/tmp"
        val template = "$dir/$prefix-XXXXXX"
        // UTF-8 with its NUL, as a path is: a TMPDIR is not always ASCII.
        val path = template.cstr.getPointer(this)
        val fd = mkstemp(path)
        if (fd <
            0
        ) {
            throw PeerCertificateException(
                PeerCertificateFailure.PemFilesFailed(PlatformDetail.Text("mkstemp($template) errno=$errno")),
            )
        }
        MadeFile(fd, path.toKString())
    }

/** Writes [content] into [made] and closes it; a write that fails, however, leaves the file to the call's removal. */
private fun SetupLaneProof.writeAndClose(
    made: MadeFile,
    content: ReadBuffer,
) {
    val failedErrno =
        try {
            writeFully(made.fd, content)
        } finally {
            close(made.fd)
        }
    if (failedErrno !=
        0
    ) {
        throw PeerCertificateException(
            PeerCertificateFailure.PemFilesFailed(PlatformDetail.Text("write(${made.path}) errno=$failedErrno")),
        )
    }
}

/**
 * Writes all of [content]'s remaining bytes to [fd]: from its native memory where it has one, else from a native copy;
 * 0 on success, else the errno.
 */
private fun writeFully(
    fd: Int,
    content: ReadBuffer,
): Int {
    val start = content.position()
    val total = content.remaining()
    return when (val native = content.nativeMemoryAccess) {
        null ->
            memScoped {
                val copy = allocArray<ByteVar>(total)
                for (i in 0 until total) copy[i] = content[start + i]
                writeAll(fd, copy.toLong(), total)
            }
        else -> writeAll(fd, native.nativeAddress + start, total)
    }
}

/** Writes the [total] bytes at [address] to [fd]; 0 on success, else the errno. */
private fun writeAll(
    fd: Int,
    address: Long,
    total: Int,
): Int {
    var offset = 0
    while (offset < total) {
        val written = write(fd, (address + offset).toCPointer<ByteVar>(), (total - offset).convert())
        if (written < 0) {
            if (errno == EINTR) continue
            return errno
        }
        offset += written.toInt()
    }
    return 0
}
