package com.ditchoom.tcp.internal.seat

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.ditchoom.transport.NoLimitReason
import java.io.FileDescriptor
import java.nio.channels.SocketChannel

/** `TCP_NOTSENT_LOWAT`: in the kernel's headers (linux/tcp.h) and every Android kernel since 3.12, but not in [OsConstants]. */
private const val TCP_NOTSENT_LOWAT = 25

/**
 * Android is Linux: the kernel stops a write at the limit. Its socket options are the platform's own (`android.system.Os`), so no
 * library is shipped: the descriptor is a duplicate of the channel's (`ParcelFileDescriptor.fromSocket`), closed when the seat
 * leaves its loop. The kernel's unsent bytes and the round trip have no public call here, so the limit runs without a stall
 * halving, and a snapshot of the unsent bytes is not taken.
 */
internal actual fun openUnsentSocket(channel: SocketChannel): UnsentOpened =
    try {
        UnsentOpened.Ready(OsSocket(ParcelFileDescriptor.fromSocket(channel.socket()), channel), counted = false)
    } catch (e: Exception) {
        UnsentOpened.Refused(NoLimitReason.UnsupportedHost("android: ${e.javaClass.simpleName}"))
    }

private class OsSocket(
    private var duplicate: ParcelFileDescriptor?,
    private val channel: SocketChannel,
) : UnsentSocket {
    private fun fd(): FileDescriptor? = if (channel.isOpen) duplicate?.fileDescriptor else null

    override fun setUnsentLowat(bytes: Int): Boolean {
        val fd = fd() ?: return false
        return try {
            Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_NOTSENT_LOWAT, bytes)
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun unsent(): Long = -1L

    override fun roundTripNanos(): Long = 0L

    override fun release() {
        val held = duplicate ?: return
        duplicate = null
        try {
            held.close()
        } catch (_: Exception) {
            // Closed already.
        }
    }
}
