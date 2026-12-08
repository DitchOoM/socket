package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.core.conn.AccessGuard
import com.ditchoom.socket.quic.core.conn.MismatchResponse
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.udp.DatagramBatchIo
import com.ditchoom.socket.quic.core.udp.PinHandle
import com.ditchoom.socket.quic.core.udp.Pinning
import com.ditchoom.socket.quic.core.udp.SocketPin
import com.ditchoom.socket.quic.loadQuicheApi
import com.ditchoom.socket.transport.NetworkId
import com.ditchoom.socket.transport.NetworkKind
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import java.nio.channels.DatagramChannel
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * A radio source standing in for Android's: it records what it was asked, pins each JDK channel through [pinning] (as
 * `Network.bindSocket` does), answers through [answer], reports the radio's [states], and counts its releases.
 */
internal class FakeRadios(
    private val pinning: (DatagramChannel) -> Pinning = { Pinning.Pinned },
    private val answer: suspend (NetworkKind.Radio, SocketPin.Network, FakeRadios) -> RadioAnswer = { _, pin, radios ->
        RadioAnswer.Attached(pin, radios.states)
    },
) {
    val asked = CopyOnWriteArrayList<NetworkKind.Radio>()

    /** Whether each channel pinned was still unbound, in order. */
    val pinnedUnbound = CopyOnWriteArrayList<Boolean>()

    /** Whether the attached network is still the radio's. */
    val states = MutableStateFlow(RadioNow.Attached)
    private val releaseCount = AtomicInteger()
    private val released = Channel<Unit>(Channel.UNLIMITED)

    val releases: Int get() = releaseCount.get()

    /** Waits, bounded, until the request was let go once more. */
    suspend fun awaitRelease() = withTimeout(RIG_WAIT) { released.receive() }

    val source =
        RadioSource.Pinnable(setOf(NetworkKind.Wifi, NetworkKind.Cellular)) { radio ->
            asked += radio
            val pin =
                SocketPin.Network(
                    NetworkId.Link(radio, RIG_HANDLE),
                    PinHandle.Channel { channel ->
                        pinnedUnbound += channel.localAddress == null
                        pinning(channel)
                    },
                )
            RadioRequest(
                answer = { answer(radio, pin, this) },
                release = {
                    releaseCount.incrementAndGet()
                    released.trySend(Unit)
                },
            )
        }
}

/** A core connect to [port] on loopback with [radios] for its radio source, on [loops]. */
internal suspend fun pinnedConnect(
    port: Int,
    options: QuicOptions,
    radios: RadioSource,
    loops: LoopSet,
    wrapIo: (DatagramBatchIo) -> DatagramBatchIo = { it },
): CoreClient =
    onIo {
        coreConnect(
            loops = loops,
            mismatch = MismatchResponse.Fail,
            host = RIG_LOOPBACK,
            port = port,
            serverName = "localhost",
            options = options,
            factory = BufferFactory.Default,
            api = loadQuicheApi(),
            deadline = ConnectDeadline.after(RIG_WAIT),
            readPolicy = ReadPolicy.Bounded(RIG_WAIT),
            writePolicy = WritePolicy.Bounded(RIG_WAIT),
            flight = TEST_FLIGHT,
            access = AccessGuard.Unguarded,
            radios = radios,
            wrapIo = wrapIo,
        )
    }

internal const val RIG_HANDLE = 7L
internal const val RIG_LOOPBACK = "127.0.0.1"
internal val RIG_WAIT = 10.seconds
