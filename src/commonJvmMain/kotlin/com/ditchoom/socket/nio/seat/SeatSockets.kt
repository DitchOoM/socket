@file:OptIn(InternalSocketLoopApi::class)

package com.ditchoom.socket.nio.seat

import com.ditchoom.socket.AttemptVerdict
import com.ditchoom.socket.ClientToServerSocket
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.candidatesFor
import com.ditchoom.socket.connectRace
import com.ditchoom.socket.loop.InternalSocketLoopApi
import com.ditchoom.socket.nio.util.openSocketChannel
import com.ditchoom.socket.offTheAndroidMainThread
import com.ditchoom.socket.useAsyncChannels
import com.ditchoom.socket.useNioBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.SocketChannel

/** Which JVM TCP transport `allocate()` builds. Internal: `-Dsocket.jvm.tcp=loop|nio2` chooses; callers never see it. */
internal enum class JvmTcpTransport {
    /** Non-blocking NIO seated on the shared owned loops ([TcpSeat]): the default on Linux and macOS. */
    OwnedLoop,

    /**
     * NIO2 asynchronous channels where the runtime has them (else NIO, as `useNioBlocking` says): the default on Android,
     * Windows and every other JVM, and the fallback where the loop is the default.
     */
    Nio2,
    ;

    internal companion object {
        /**
         * The default on [osName] (`os.name`) and [vmName] (`java.vm.name`). The loop on Linux and macOS, where it
         * measured faster on every throughput and latency row (12-06: Linux 1.4–1.8× throughput, 0.77× round trip;
         * macOS 1.75× many-connection ops at a tenth of the CPU). Android reports `os.name` Linux, so it is told apart
         * by its VM: there the loop's round trip measured 1.21–1.24× slower, so NIO2 stays. Windows was not measured.
         */
        fun defaultFor(
            osName: String,
            vmName: String,
        ): JvmTcpTransport =
            when {
                vmName.contains("Dalvik", ignoreCase = true) -> Nio2
                osName == "Linux" -> OwnedLoop
                osName.startsWith("Mac OS", ignoreCase = true) -> OwnedLoop
                else -> Nio2
            }

        /** `socket.jvm.tcp`'s value as a transport; an unknown value fails loudly rather than pick one silently. */
        fun named(value: String): JvmTcpTransport =
            when (value) {
                "loop" -> OwnedLoop
                "nio2" -> Nio2
                else -> throw IllegalArgumentException("-D$TRANSPORT_PROPERTY takes loop or nio2, got '$value'")
            }

        val platformDefault: JvmTcpTransport by lazy(LazyThreadSafetyMode.PUBLICATION) {
            defaultFor(System.getProperty("os.name").orEmpty(), System.getProperty("java.vm.name").orEmpty())
        }
    }
}

/**
 * The transport `allocate()` builds, read at each `allocate()` so a test of another module (which cannot see this
 * internal) chooses it with the system property: `-Dsocket.jvm.tcp=loop` or `nio2`. Without it, flags moved off their
 * defaults (`useAsyncChannels = false`, `useNioBlocking = true`) ask for the NIO they name, under [JvmTcpTransport.Nio2];
 * otherwise [JvmTcpTransport.platformDefault].
 */
internal var jvmTcpTransport: JvmTcpTransport
    get() =
        System.getProperty(TRANSPORT_PROPERTY)?.let(JvmTcpTransport::named)
            ?: if (!useAsyncChannels || useNioBlocking) JvmTcpTransport.Nio2 else JvmTcpTransport.platformDefault
    set(value) {
        System.setProperty(
            TRANSPORT_PROPERTY,
            when (value) {
                JvmTcpTransport.OwnedLoop -> "loop"
                JvmTcpTransport.Nio2 -> "nio2"
            },
        )
    }

private const val TRANSPORT_PROPERTY = "socket.jvm.tcp"

/** The client side, connected through a seat on the next shared loop. */
internal class SeatClientToServerSocket(
    config: TransportConfig,
) : SeatClientSocket(config),
    ClientToServerSocket {
    override suspend fun open(
        port: Int,
        hostname: String?,
    ) = offTheAndroidMainThread { connect(port, hostname) }

    private suspend fun connect(
        port: Int,
        hostname: String?,
    ) {
        val timeout = config.connectTimeout
        val host = hostname ?: "localhost"
        val won =
            connectRace(
                candidates = config.nameResolution.candidatesFor(host),
                pacing = config.connectPacing,
                verdict = AttemptVerdict::of,
                close = {
                    it.close()
                    it.channel.close()
                },
            ) { candidate ->
                val channel = openSocketChannel()
                channel.configureBlocking(false)
                val attempt = TcpSeat(channel, TcpSeat.loops.next(), chunks())
                try {
                    withTimeout(timeout) { attempt.connect(InetSocketAddress(InetAddress.getByName(candidate.ip), port)) }
                    attempt
                } catch (e: Throwable) {
                    attempt.close()
                    channel.close()
                    throw e
                }
            }
        seated(won)
        try {
            applySocketOptions(config.io)
            config.tls?.let { initTls(hostname, port, it, timeout) }
        } catch (e: Throwable) {
            won.close()
            won.channel.close()
            throw e
        }
    }
}

/** The server side of an accepted connection, seated on the next shared loop. */
internal class SeatServerToClientSocket(
    channel: SocketChannel,
    config: TransportConfig,
) : SeatClientSocket(config) {
    init {
        channel.configureBlocking(false)
        seated(TcpSeat(channel, TcpSeat.loops.next(), chunks()))
    }
}
