@file:OptIn(InternalTcpNatApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.tcp.NoLimitReason
import com.ditchoom.tcp.natives.InternalTcpNatApi
import com.ditchoom.tcp.natives.TcpNat
import com.ditchoom.tcp.natives.TcpNatHost
import com.ditchoom.tcp.natives.TcpNatLibrary
import com.ditchoom.tcp.natives.TcpNatLoadRefusal
import java.nio.channels.SocketChannel

internal actual fun openUnsentSocket(channel: SocketChannel): UnsentOpened {
    val os = System.getProperty("os.name").lowercase()
    val darwin = "mac" in os || "darwin" in os
    if (!darwin && "linux" !in os) return UnsentOpened.Refused(NoLimitReason.UnsupportedHost(os))
    val nat =
        try {
            // Never a load here, on the thread that opens the connection: the library is loaded where the open was prepared.
            TcpNatLibrary.opened()
        } catch (refused: TcpNatLoadRefusal) {
            return UnsentOpened.Refused(NoLimitReason.NativeCallUnavailable(artifactOf(refused), refused.message.orEmpty()))
        } catch (passing: java.io.IOException) {
            // Not loaded (yet): this connection works without the call; the next open's preparation loads again.
            return UnsentOpened.Refused(NoLimitReason.NativeCallUnavailable(hostArtifact(), passing.toString()))
        } catch (broken: LinkageError) {
            // A library that loads but a binding that cannot link: the connection works as it did.
            return UnsentOpened.Refused(NoLimitReason.NativeCallUnavailable(hostArtifact(), broken.toString()))
        }
    val fd = nat.fdOf(channel)
    if (fd < 0) {
        return UnsentOpened.Refused(
            NoLimitReason.NativeCallUnavailable(hostArtifact(), "this JDK's channel does not expose its descriptor (fdVal)"),
        )
    }
    return UnsentOpened.Ready(NatSocket(nat, fd, channel), counted = darwin)
}

private fun hostArtifact(): String = runCatching { TcpNatHost.ofThisJvm().artifact }.getOrDefault("tcp-natives-all")

private fun artifactOf(refused: TcpNatLoadRefusal): String = refused.artifact ?: hostArtifact()

/** [fd] of [channel] through [nat]: a call is made only while the channel is open, so a descriptor that was closed is never touched. */
private class NatSocket(
    private val nat: TcpNat,
    private val fd: Int,
    private val channel: SocketChannel,
) : UnsentSocket {
    override fun setUnsentLowat(bytes: Int): Boolean = channel.isOpen && nat.setUnsentLowat(fd, bytes) == 0

    override fun unsent(): Long = if (channel.isOpen) nat.unsent(fd).let { if (it < 0) -1L else it } else -1L

    override fun roundTripNanos(): Long = if (channel.isOpen) nat.roundTripNanos(fd) else 0L
}
