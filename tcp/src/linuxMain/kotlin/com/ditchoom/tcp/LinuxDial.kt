@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dialed
import com.ditchoom.address.SocketAddress
import com.ditchoom.tcp.linux.*
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.PutOn
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.notPut
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocPointerTo
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import platform.posix.AF_UNSPEC
import platform.posix.ENODEV
import platform.posix.EPERM
import platform.posix.SOCK_CLOEXEC
import platform.posix.SOCK_STREAM
import platform.posix.errno
import platform.posix.memset
import platform.posix.socket
import kotlin.coroutines.cancellation.CancellationException

/** [block] with [candidate] as the system's own address record, which lives until it returns. */
internal inline fun <T> withAddressRecord(
    candidate: SocketAddress,
    dialed: Dialed,
    block: (addrinfo) -> T,
): T =
    memScoped {
        val hints = alloc<addrinfo>()
        memset(hints.ptr, 0, sizeOf<addrinfo>().convert())
        hints.ai_family = AF_UNSPEC
        hints.ai_socktype = SOCK_STREAM
        hints.ai_protocol = IPPROTO_TCP
        hints.ai_flags = AI_NUMERICHOST
        val result = allocPointerTo<addrinfo>()
        val ret = getaddrinfo(candidate.ip.toString(), candidate.port.number.toString(), hints.ptr, result.ptr)
        if (ret != 0) {
            // A numeric literal that getaddrinfo refuses names no host to look up: it is a bad address for this socket family.
            throw TransportException(
                TransportFailure.Connect.Unclassified(
                    dialed,
                    PlatformDetail.Text("getaddrinfo(${candidate.ip}) failed: ${gai_strerror(ret)?.toKString() ?: "unknown"}"),
                ),
            )
        }
        val entry =
            result.value?.pointed ?: throw TransportException(
                TransportFailure.Connect.Unclassified(dialed, PlatformDetail.Text("No address found for ${candidate.ip}")),
            )
        try {
            block(entry)
        } finally {
            freeaddrinfo(result.value)
        }
    }

/** A new non-blocking stream socket of [family] for a dial, with [options] set: a failure closes it and names what was dialled. */
internal fun dialSocket(
    family: Int,
    options: TcpOptions,
    binding: NetworkBinding,
    dialing: WhileDialing.To,
): Int {
    val fd = socket(family, SOCK_STREAM or SOCK_CLOEXEC, 0)
    if (fd < 0) throw mapErrnoToException(errno, "socket", dialing)
    try {
        setNonBlocking(fd)
        applySocketOptions(fd, options)
        putOn(fd, binding, dialing.dialed)
        return fd
    } catch (e: Throwable) {
        closeSocket(fd)
        throw e
    }
}

/** [fd] on the network of [binding] before it connects to [dialed], or a throw: it is never left on another. */
private fun putOn(
    fd: Int,
    binding: NetworkBinding,
    dialed: Dialed,
) {
    val pin =
        when (binding) {
            NetworkBinding.DefaultRoute -> return
            is NetworkBinding.To -> binding.pin
        }
    val put =
        when (pin) {
            is NetworkPin.Interface -> putOnInterface(fd, pin.index)
            is NetworkPin.Handle, is NetworkPin.Kind -> PutOn.Refused(NetworkRefusal.CannotChoose)
        }
    if (put is PutOn.Refused) throw notPut(dialed, put.why)
}

/** `SO_BINDTOIFINDEX`, which asks for no privilege since Linux 5.7 while the socket is on no interface; an older kernel refuses it (EPERM). */
internal fun putOnInterface(
    fd: Int,
    index: Int,
): PutOn =
    when (ditchoom_put_on_interface(fd, index)) {
        0 -> PutOn.TheNetwork
        -EPERM -> PutOn.Refused(NetworkRefusal.NotPermitted)
        -ENODEV -> PutOn.Refused(NetworkRefusal.NoneIsHere)
        else -> PutOn.Refused(NetworkRefusal.CannotChoose)
    }

/** Nothing listens at the port: the kernel connected the socket to itself (see [connectedToItself]). That is a refusal. */
internal fun refuseItself(
    fd: Int,
    dialed: Dialed,
) {
    if (connectedToItself(fd)) {
        throw TransportException(TransportFailure.Connect.Refused(dialed, PlatformDetail.Text("connected to itself")))
    }
}

/**
 * [race], ended by [closeRequested] as well as by its own outcome: a close cancels every attempt, each of which closes its own socket, and
 * this throws [ClosedFault.ClosedDuring]. A cancellation of the caller stays the caller's. What was won is given to [closeWon] when it is
 * nobody's any more.
 */
internal suspend fun <C : Any> raceUnlessClosed(
    closeRequested: CompletableDeferred<Unit>,
    closeWon: suspend (C) -> Unit,
    race: suspend () -> C,
): C {
    var connected: C? = null
    try {
        coroutineScope {
            val racing = this
            val watch =
                launch {
                    closeRequested.await()
                    racing.cancel()
                }
            try {
                connected = race()
            } finally {
                watch.cancel()
            }
        }
    } catch (e: CancellationException) {
        // The race connected, then this scope was cancelled and threw: the socket is nobody's now, so it is closed here.
        connected?.let { closeWon(it) }
        currentCoroutineContext().ensureActive()
        if (!closeRequested.isCompleted) throw e
        throw closedWhileOpening(SocketOperation.Connect)
    }
    return checkNotNull(connected) { "a connect race ended without a socket or a failure" }
}
