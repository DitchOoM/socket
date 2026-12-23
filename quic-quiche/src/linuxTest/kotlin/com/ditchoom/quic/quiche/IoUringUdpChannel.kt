@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.io.loop.uring.RingCompletion
import com.ditchoom.io.loop.uring.expiryAfter
import com.ditchoom.io.loop.uring.linux.io_uring_prep_recv
import com.ditchoom.io.loop.uring.linux.io_uring_prep_send
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.convert
import kotlinx.cinterop.toCPointer
import platform.posix.ECANCELED
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A connected io_uring UDP channel for the linuxTest proxies (impairment, passive migration). Not a
 * production channel: production Linux QUIC sends and receives through udp's channels, which close a
 * descriptor only when the last submit on it has ended. This one closes its descriptor at once, so a test
 * closes it only once nothing is submitting on it.
 *
 * [receive] suspends via [IoUringManager.submitAndWait] until a datagram arrives — zero CPU when idle.
 * [send] submits an io_uring send and awaits completion.
 */
internal class IoUringUdpChannel(
    private val fd: Int,
) {
    suspend fun receive(buffer: PlatformBuffer): Int {
        val ptr = buffer.nativeMemoryAccess!!.nativeAddress.toCPointer<ByteVar>()!!
        return IoUringManager
            .submitAndWait(expiryAfter(1.seconds, TimeSource.Monotonic)) { sqe, _ ->
                io_uring_prep_recv(sqe, fd, ptr, buffer.capacity.convert(), 0)
            }.sliceResult()
    }

    suspend fun send(
        buffer: PlatformBuffer,
        len: Int,
        target: SendTarget,
    ): SendOutcome {
        // Connected socket — always sends to the connected peer, so a [SendTarget.ServerReply] does not apply.
        val ptr = buffer.nativeMemoryAccess!!.nativeAddress.toCPointer<ByteVar>()!!
        return sendOutcomeOf {
            IoUringManager
                .submitAndWait(expiryAfter(1.seconds, TimeSource.Monotonic)) { sqe, _ ->
                    io_uring_prep_send(sqe, fd, ptr, len.convert(), 0)
                }.sliceResult()
        }
    }

    fun close() {
        platform.posix.close(fd)
    }
}

/**
 * What these test channels' one-second slices report: the kernel's result, or a cancelled one (`-ECANCELED`) when the slice's deadline
 * ended the operation. Every caller treats a non-positive receive as "nothing yet" and loops. Closing a descriptor does not end an
 * operation the ring holds (it keeps its own file reference), so a receive parked on a closed channel ends only when its slice does.
 */
internal fun RingCompletion.sliceResult(): Int =
    when (this) {
        is RingCompletion.Kernel -> result
        RingCompletion.DeadlineExpired -> -ECANCELED
    }
