@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/**
 * One conversation of an app with a peer, to record: the app's calls on one side, the bytes the peer sends on the other. The
 * client under test is built on [transport] and keeps its inputs in [recorder] (its `withReplay`).
 */
public class Conversation internal constructor(
    private val cutAt: Int,
    flush: Int = DEFAULT_FLUSH,
) {
    /** Where the client under test keeps its inputs. */
    public val recorder: Recorder<FromStart> = Recorder(4.MiB, WhenFull.Stop)

    /** The network the client runs on: virtual time, one link, opened by [connect]. */
    public val transport: VirtualTransport = VirtualTransport(VirtualClock(), LinkInfo.ByteStream, flush, BufferFactory.managed())
    private lateinit var link: MachineHarness

    /** How many bytes the peer has sent. */
    internal var sent: Int = 0
        private set

    /** Runs [block] as the app does: now, until it waits. A call made here before [connect] is made before there is a link. */
    public fun app(block: suspend () -> Unit): Unit = block.startCoroutine(Continuation(EmptyCoroutineContext) { it.getOrThrow() })

    /** The link comes up: the client's dial is answered. */
    public fun connect() {
        link = transport.open()
    }

    /** The peer sends [text]. In the replays that cut the peer's bytes, it arrives in two pieces when the cut falls inside it. */
    public fun peerSends(text: String) {
        val at = cutAt - sent
        sent += text.length
        if (at in 1 until text.length) {
            feed(text.substring(0, at))
            feed(text.substring(at))
        } else {
            feed(text)
        }
    }

    /** The peer sends [bytes]: as [peerSends] for text, they arrive in two pieces in the replays that cut inside them. */
    public fun peerSends(bytes: ReadBuffer) {
        val length = bytes.remaining()
        val at = cutAt - sent
        sent += length
        val from = bytes.position()
        if (at in 1 until length) {
            feed(bytes.slice(from, at))
            feed(bytes.slice(from + at, length - at))
        } else {
            feed(bytes.slice(from, length))
        }
    }

    /**
     * The peer reads what the client has written and has room for more, until the client has nothing more to write now: answers how many
     * bytes it took. A client that uploads more than one flush holds the rest until the peer takes some.
     */
    public fun peerTakes(): Long {
        var total = 0L
        do {
            transport.advance(TURN)
            val taken = link.writtenBytes().remaining()
            total += taken
            link.room(Int.MAX_VALUE)
        } while (taken > 0)
        return total
    }

    private fun feed(bytes: ReadBuffer) {
        transport.advance(TURN)
        link.feed(bytes)
    }

    private fun feed(text: String) {
        transport.advance(TURN)
        link.feed(text)
    }

    internal fun over() {
        transport.advance(TURN)
        // A client that ended the link itself (an app that gave up on a call) has nothing more to finish.
        if (!link.isEnded) link.finish()
    }

    public companion object {
        /** The bytes a link takes of the client's output in one flush when a test does not say. */
        public const val DEFAULT_FLUSH: Int = 64 * 1024

        private const val TURN = 1_000L
    }
}

/**
 * Records what [talk] says happens to [protocol]'s client, saves it as a file, and plays the file back: once whole, and once
 * more for every place the peer's bytes can be cut in two. Each play must come out the same as the recording
 * ([Played.assertSameAsRecorded]); the first that does not throws. A client that does not give the same bytes or the same
 * answers however its input is cut, or whose live and replayed behaviour differ, fails here.
 *
 * ```
 * @Test fun sensorReplays() = protocolReplayTest(SensorProtocol()) {
 *     val sensor = Sensor(transport, settings.withReplay(recorder))
 *     app { sensor.read("t1") }
 *     app { sensor.run() }
 *     connect()
 *     peerSends("21\n")
 * }
 * ```
 *
 * [flush] is the most the link takes of the client's output in one flush: a client that writes more holds the rest until the peer takes
 * some ([Conversation.peerTakes]). Answers how many recordings were played.
 */
public fun protocolReplayTest(
    protocol: Protocol,
    flush: Int = Conversation.DEFAULT_FLUSH,
    talk: Conversation.() -> Unit,
): Int {
    var cut = 0
    while (true) {
        val one = Conversation(cut, flush)
        try {
            one.talk()
            one.over()
            val file = one.recorder.recording().encode(BufferFactory.managed(), protocol.name, RealBytesOnCi.Allow)
            replayTest(recordingOf(file), protocol) { it.assertSameAsRecorded() }
            cut++
            if (cut >= one.sent) return cut
        } finally {
            one.recorder.release()
        }
    }
}
