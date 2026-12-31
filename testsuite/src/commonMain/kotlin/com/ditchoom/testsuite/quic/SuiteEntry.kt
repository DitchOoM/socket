package com.ditchoom.testsuite.quic

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.read
import com.ditchoom.quic.readEach
import com.ditchoom.quic.write
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// The suites' few steps on the 5.0 entry points (QuicConnection.connect / QuicListener.bind), kept in one place so every suite reads as the
// behaviour it tests. Internal: :testsuite is published, and a test helper must not become its API.

/** The one protocol the suites' endpoints offer unless a test names its own. */
internal val TEST_ALPN: Alpn = Alpn("test")

/** The dual-stack wildcard [QuicListener.Companion.bind] binds by default: IPv4 clients reach it at their mapped addresses. */
internal const val ANY_HOST = "::"

/** The bound a suite's single read waits: far above a loopback round trip, far below a test's own deadline. */
internal val BOUNDED_READ: Deadline = Deadline.Within(5.seconds)

/**
 * Serves with [tls] and [options] on [host]:[port], runs [block] with the listener, and closes the listener when [block]
 * ends; a serve that answered why nothing is served fails the test with that answer.
 */
internal suspend fun <R> withListener(
    tls: QuicTlsConfig,
    options: QuicClientOptions,
    port: Int = 0,
    host: String = ANY_HOST,
    alpn: Alpn = TEST_ALPN,
    block: suspend CoroutineScope.(QuicListener<QuicConnection>) -> R,
): R =
    coroutineScope {
        val caller = this
        connectionScope {
            val listener =
                bindQuic(
                    Quiche,
                    BindTo.at(
                        IpAddress(host),
                        if (port ==
                            0
                        ) {
                            LocalPort.Ephemeral
                        } else {
                            LocalPort.At(Port(port))
                        },
                    ),
                    alpn,
                    tls,
                    options.forServer(),
                ).getOrElse { throw AssertionError("nothing served on $host:$port: $it") }
            caller.block(listener)
        }
    }

/**
 * [connectQuic]'s block form: connects, runs [block] on the connection and answers its value; a connect that answered
 * why there is no connection fails the test with that answer.
 */
internal suspend fun <R> withConnection(
    host: String,
    port: Int,
    options: QuicClientOptions,
    timeout: Duration,
    alpn: Alpn = TEST_ALPN,
    block: suspend (QuicConnection) -> R,
): R =
    connectQuic(Quiche, Dial(host, port), alpn, options, within(timeout)) { block(this) }.getOrElse {
        throw AssertionError("not connected to $host:$port: $it")
    }

/** Why [this] has no value, or null when it has one. */
internal fun <T> Outcome<T, Failure>.failure(): Failure? = fold({ null }, { it })

/** The default transport with [timeout] as the bound of a whole connect. */
internal fun within(timeout: Duration): TransportConfig = TransportConfig.Default.withConnectTimeout(timeout)

/** The stream an open made, or the test fails with why none was opened. */
internal fun <S> Outcome<S, StreamNotOpened>.orFail(): S = getOrElse { throw AssertionError("no stream opened: $it") }

/** The receiving direction of a stream the peer opened. */
internal fun receiveOf(incoming: QuicIncomingStream): QuicReceiveStream =
    when (incoming) {
        is QuicStream -> incoming.receive
        is QuicReceiveStream -> incoming
    }

/** Echoes every chunk of a bidirectional stream back until the peer's end; a stream the peer only sends on is drained. */
internal suspend fun echoStream(incoming: QuicIncomingStream) {
    when (incoming) {
        is QuicStream -> incoming.receive.seam.readEach { incoming.send.seam.write(it) }
        is QuicReceiveStream -> incoming.seam.readEach { }
    }
}

/** [text] as UTF-8 in native memory a stream or a datagram can send from; the caller frees it. */
internal fun nativeText(text: String): PlatformBuffer =
    BufferFactory.deterministic().allocate((text.length.coerceAtLeast(1)).bytes).apply {
        writeText(text, Utf8.Strict)
        resetForRead()
    }

/** Writes [text], finishing the stream after it when [finish] says so; the buffer is freed once the write returned. */
internal suspend fun QuicSendStream.writeText(
    text: String,
    finish: Finish = Finish.No,
    policy: Deadline = writePolicy,
): StreamWrite {
    val out = nativeText(text)
    return try {
        when (finish) {
            Finish.No -> seam.write(out, SendEnd.More, policy)
            Finish.Yes -> seam.write(out, SendEnd.Finish, policy)
        }
    } finally {
        out.freeIfNeeded()
    }
}

/** Whether [writeText] ends the stream with its bytes. */
internal enum class Finish { No, Yes }

/** The text one read carried, or why the read had none. */
internal suspend fun QuicReceiveStream.readText(policy: Deadline = readPolicy): ScopedRead<String> =
    seam.read(policy) { it.readText(it.remaining()) }

/**
 * Reads until [length] characters of ASCII arrived (an echo may come back in several chunks) and answers them, or fails
 * the test naming how far it got and why the stream gave no more.
 */
internal suspend fun QuicReceiveStream.readExactly(
    length: Int,
    policy: Deadline = readPolicy,
): String {
    val text = StringBuilder(length)
    while (text.length < length) {
        readText(policy).fold({ text.append(it) }, { throw AssertionError("the stream gave ${text.length}/$length bytes, then $it") })
    }
    return text.toString()
}

/** Reads every chunk until the stream gives no more, and answers the text with why it ended. */
internal suspend fun QuicReceiveStream.readToEnd(policy: Deadline = readPolicy): Pair<String, ScopedRead.NoData> {
    val text = StringBuilder()
    while (true) {
        readText(policy).fold({ text.append(it) }, { return text.toString() to it })
    }
}
