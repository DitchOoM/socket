@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.GoodbyeOutcome
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.conscrypt.Conscrypt
import java.nio.ByteBuffer
import java.security.Provider
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Post-handshake work of the engine is done or ends the connection: what a real engine asks for after its handshake, when the
 * peer sends a handshake message on an open connection. Two engines joined in memory, ours behind [TlsRecords] on either
 * side (the JDK's, and as the client Android's Conscrypt too), the bytes together and one at a time. [NoRepeatEngine] fails a read that asks the engine the same again.
 */
class TlsPostHandshakeTests {
    private fun everyWay(block: (Side, chunk: Int) -> Unit) {
        for (side in Side.entries) for (chunk in listOf(Int.MAX_VALUE, 1)) block(side, chunk)
    }

    @Test
    fun aRenegotiationEndsTheConnectionAfterWhatCameBefore() =
        everyWay { side, chunk ->
            for ((after, provider) in listOf(
                "" to null,
                "after" to null,
                "" to Conscrypt.newProvider(),
                "after" to Conscrypt.newProvider(),
            )) {
                val open = open(side, "TLSv1.2", provider)
                val before = seal(open.peer, "before")
                val again = open.peer.beginAgain()
                val data = if (after.isEmpty()) ByteArray(0) else seal(open.peer, after)
                open.arrive(before + again + data, chunk)
                val where = "$side, $chunk at a time, then \"$after\", $provider"
                val (text, failure) = open.readToTheEnd()
                assertEquals("before", text, where)
                assertIs<TransportFailure.Tls>(failure, where)
                assertTrue("new handshake" in failure.description, "$where: ${failure.description}")
                assertEquals("" to failure, open.readToTheEnd(), "the read after, $where")
                assertIs<TransportFailure.Tls>(
                    assertIs<TransportException>(runCatching { open.write("more") }.exceptionOrNull(), where).failure,
                    where,
                )
            }
        }

    @Test
    fun aMessageTls13DoesNotHaveAfterTheHandshakeEndsTheConnection() =
        everyWay { side, chunk ->
            for (type in listOf(HELLO_REQUEST, CLIENT_HELLO, SERVER_HELLO, ENCRYPTED_EXTENSIONS, CERTIFICATE, CERTIFICATE_REQUEST)) {
                val open = open(side, "TLSv1.3")
                val before = seal(open.peer, "before")
                val message = open.peer.handshakeMessage(type)
                open.arrive(before + message + seal(open.peer, "after"), chunk)
                val where = "$side, type $type, $chunk at a time"
                val (text, failure) = open.readToTheEnd()
                assertEquals("before", text, where)
                assertIs<TransportFailure.Tls>(failure, where)
                assertEquals("" to failure, open.readToTheEnd(), "the read after, $where")
            }
        }

    @Test
    fun aKeyUpdateIsTakenAndTheNextWriteStillOpensAtThePeer() =
        everyWay { side, chunk ->
            for (provider in listOf(null, Conscrypt.newProvider())) {
                val open = open(side, "TLSv1.3", provider)
                open.arrive(seal(open.peer, "before") + open.peer.beginAgain() + seal(open.peer, "after"), chunk)
                val where = "$side, $chunk at a time, $provider"
                val (text, failure) = open.readToTheEnd()
                assertEquals("beforeafter", text, "$where: $failure")
                assertEquals<TransportFailure>(TransportFailure.Closed.EndUnconfirmed, failure, where)
                assertEquals(4, open.write("mine").count, where)
                assertEquals("mine", open.peerReads(), where)
            }
        }

    /**
     * A connection that only reads still answers the peer's KeyUpdate: nothing of ours is written, no write is waiting, yet the
     * answer leaves, and the peer opens it and what we send after it.
     */
    @Test
    fun aKeyUpdateRequestIsAnsweredByAConnectionThatOnlyReads() =
        everyWay { side, chunk ->
            for (provider in listOf(null, Conscrypt.newProvider())) {
                val open = open(side, "TLSv1.3", provider)
                open.arrive(seal(open.peer, "before") + open.peer.beginAgain(), chunk)
                val where = "$side, $chunk at a time, $provider"
                val (text, _) = open.readToTheEnd()
                assertEquals("before", text, where)
                assertEquals(0, open.sent.size, "$where: the read itself sent nothing")
                open.runAnswers()
                // Conscrypt (BoringSSL) answers a KeyUpdate only when the application next writes: there is nothing to send before it.
                if (provider == null) assertTrue(open.sent.isNotEmpty(), "$where: the answer left")
                assertEquals("", open.peerReads(), "$where: the answer opens at the peer and carries no text")
                assertEquals(3, open.write("yes").count, where)
                assertEquals("yes", open.peerReads(), where)
            }
        }

    /**
     * The answers never make a read wait for the socket: with the socket full the reads go on, and what is written after them goes out
     * after them, so the peer opens everything in the order it was sealed.
     */
    @Test
    fun aFullSocketMakesNoReadWaitAndTheAnswersGoOutBeforeALaterWrite() =
        everyWay { side, chunk ->
            for (provider in listOf(null, Conscrypt.newProvider())) {
                val open = open(side, "TLSv1.3", provider)
                val full = CompletableDeferred<Unit>()
                open.socketFull = full
                val requests = 5
                var wire = seal(open.peer, "start")
                repeat(requests) { wire += open.peer.beginAgain() + seal(open.peer, "d$it") }
                open.arrive(wire, chunk)
                val where = "$side, $chunk at a time, $provider"
                val sending = CoroutineScope(Dispatchers.IO).async { open.runAnswers() }
                val (text, failure) = open.readToTheEnd()
                assertEquals(
                    "start" +
                        (0 until requests).joinToString("") {
                            "d$it"
                        },
                    text,
                    "$where: every read returned though the socket took nothing: $failure",
                )
                assertEquals(0, open.sent.size, "$where: the socket took nothing yet")
                val late = CoroutineScope(Dispatchers.IO).async { open.write("late") }
                full.complete(Unit)
                runBlocking { withTimeout(10.seconds) { sending.await() } }
                runBlocking { withTimeout(10.seconds) { late.await() } }
                open.runAnswers()
                assertEquals("late", open.peerReads(), where)
            }
        }

    /** KeyUpdates in a row are counted: past the limit the connection ends, typed, once the answers asked for have gone. */
    @Test
    fun keyUpdatesInARowPastTheLimitAreRefused() =
        everyWay { side, chunk ->
            // A byte at a time, so each request is a read of its own: the engine answers requests that come in one read with one record.
            if (chunk != 1) return@everyWay
            val open = open(side, "TLSv1.3")
            open.answers = Answers.Inline
            val where = "$side, $chunk at a time"
            open.arrive(seal(open.peer, "before") + (0 until 40).fold(ByteArray(0)) { all, _ -> all + open.peer.beginAgain() }, chunk)
            val (text, failure) = open.readToTheEnd()
            assertEquals("before", text, "$where: $failure")
            assertIs<TransportFailure.Tls>(failure, "$where: $failure")
            assertTrue("KeyUpdate" in failure.description, where)
        }

    /**
     * What resets the count is data RECEIVED: a peer that rotates its keys often while it sends (a download from a server that rekeys)
     * is never refused, whatever it is we send ([keyUpdatesInARowPastTheLimitAreRefused] is the other half).
     */
    @Test
    fun manyKeyUpdatesWithDataReceivedBetweenThemAreNeverRefused() =
        everyWay { side, chunk ->
            if (chunk != 1) return@everyWay
            val open = open(side, "TLSv1.3")
            open.answers = Answers.Inline
            val where = "$side, $chunk at a time"
            val wire = (0 until 40).fold(ByteArray(0)) { all, i -> all + open.peer.beginAgain() + seal(open.peer, "d$i") }
            open.arrive(wire, chunk)
            val (text, failure) = open.readToTheEnd()
            assertEquals((0 until 40).joinToString("") { "d$it" }, text, "$where: $failure")
            assertEquals<TransportFailure>(TransportFailure.Closed.EndUnconfirmed, failure, where)
        }

    @Test
    fun aKeyUpdateRequestWithNothingAfterItIsTakenNotReadAsANewHandshake() =
        everyWay { side, chunk ->
            for (provider in listOf(null, Conscrypt.newProvider())) {
                val open = open(side, "TLSv1.3", provider)
                // The peer asks for a key update and sends nothing else: the read must take it (its answer goes out off the
                // read), not read it as a new handshake. The fake peer then runs dry, so the read ends with no close_notify.
                open.arrive(open.peer.beginAgain(), chunk)
                val where = "$side, $chunk at a time, $provider"
                val (text, failure) = open.readToTheEnd()
                assertEquals("", text, where)
                assertTrue(
                    failure !is TransportFailure.Tls,
                    "$where: a bare key-update request must not fail the read: ${failure.description}",
                )
            }
        }

    /** What the peer sent before we end our direction. */
    private enum class Before { Nothing, KeyUpdateUnanswered, NewHandshake, CloseNotify }

    /**
     * Ending our direction (closeWrite) and the goodbye of a close seal close_notify whatever the engine still had to do, and the
     * peer opens it; after a refused handshake a close says no goodbye, and closeWrite still ends.
     */
    @Test
    fun aCloseEndsWhateverTheEngineWasAskedBefore() {
        for (side in Side.entries) {
            for (version in listOf("TLSv1.2", "TLSv1.3")) {
                for (provider in if (side == Side.Client) listOf(null, Conscrypt.newProvider()) else listOf(null)) {
                    for (before in Before.entries) {
                        if (before == Before.KeyUpdateUnanswered && version == "TLSv1.2") continue
                        if (before == Before.NewHandshake && version == "TLSv1.3") continue
                        for (goodbye in listOf(false, true)) closes(side, version, provider, before, goodbye)
                    }
                }
            }
        }
    }

    private fun closes(
        side: Side,
        version: String,
        provider: Provider?,
        before: Before,
        goodbye: Boolean,
    ) {
        val where = "$side $version $provider, $before, goodbye $goodbye"
        val open = open(side, version, provider)
        when (before) {
            Before.Nothing -> Unit
            Before.KeyUpdateUnanswered -> open.arrive(open.peer.beginAgain() + seal(open.peer, "data"), Int.MAX_VALUE)
            Before.NewHandshake -> open.arrive(open.peer.beginAgain(), Int.MAX_VALUE)
            Before.CloseNotify -> {
                open.peer.closeOutbound()
                open.arrive(seal(open.peer, ""), Int.MAX_VALUE)
            }
        }
        // swallowed-cause-ok: the refusal itself is another test's subject; the close after it is this one's
        if (before != Before.Nothing) runBlocking { runCatching { open.records.unwrap(Duration.INFINITE).let(open.records::giveBack) } }
        runBlocking {
            if (goodbye) {
                val outcome = open.records.sayGoodbye()
                val expected = if (before == Before.NewHandshake) GoodbyeOutcome.Cut else GoodbyeOutcome.Sent
                if (outcome != GoodbyeOutcome.AlreadySent) assertEquals(expected, outcome, where)
                if (outcome == GoodbyeOutcome.Cut) return@runBlocking
            } else {
                open.records.sendCloseNotify(Duration.INFINITE)
            }
            if (before != Before.NewHandshake) assertTrue(open.peerSawTheEnd(), where)
        }
    }

    /**
     * [engine] as Android 9 and 10's Conscrypt calls its end: its outbound is done once close_notify is MADE (asked for, or as the
     * answer to the peer's), though a wrap has yet to hand it out, and a close after the peer's end drops what it still holds.
     */
    private class DoneBeforeSentEngine(
        private val engine: SSLEngine,
    ) : NoRepeatEngine(engine) {
        private enum class Notify { NotMade, Held, Dropped }

        private var notify = Notify.NotMade

        private fun made() {
            if (notify != Notify.NotMade) return
            notify = Notify.Held
            engine.closeOutbound()
        }

        override fun unwrap(
            src: ByteBuffer,
            dsts: Array<out ByteBuffer>,
            offset: Int,
            length: Int,
        ): SSLEngineResult = super.unwrap(src, dsts, offset, length).also { if (engine.isInboundDone) made() }

        override fun closeOutbound() {
            if (engine.isInboundDone) notify = Notify.Dropped else made()
        }

        override fun isOutboundDone(): Boolean = notify != Notify.NotMade

        override fun wrap(
            srcs: Array<out ByteBuffer>,
            offset: Int,
            length: Int,
            dst: ByteBuffer,
        ): SSLEngineResult =
            if (notify == Notify.Dropped) {
                SSLEngineResult(SSLEngineResult.Status.CLOSED, SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING, 0, 0)
            } else {
                super.wrap(srcs, offset, length, dst)
            }
    }

    /** close_notify is sent when the engine calls its outbound done before handing it out, and is said once. */
    @Test
    fun aCloseNotifyTheEngineStillHoldsIsSent() {
        for (side in Side.entries) {
            for (version in listOf("TLSv1.2", "TLSv1.3")) {
                for (peerEndedFirst in listOf(false, true)) {
                    for (goodbye in listOf(false, true)) {
                        val where = "$side $version, peer ended first $peerEndedFirst, goodbye $goodbye"
                        val real = open(side, version)
                        val open = Open(real.ours, real.peer, wrap = { DoneBeforeSentEngine(it) })
                        if (peerEndedFirst) {
                            open.peer.closeOutbound()
                            open.arrive(seal(open.peer, ""), Int.MAX_VALUE)
                            runBlocking { assertEquals(0, open.records.unwrap(Duration.INFINITE).remaining(), where) }
                        }
                        runBlocking {
                            if (goodbye) {
                                assertEquals(GoodbyeOutcome.Sent, open.records.sayGoodbye(), where)
                            } else {
                                open.records.sendCloseNotify(Duration.INFINITE)
                            }
                            assertTrue(open.peerSawTheEnd(), where)
                            val told = open.sent.size
                            assertEquals(GoodbyeOutcome.AlreadySent, open.records.sayGoodbye(), "again, $where")
                            assertEquals(told, open.sent.size, "nothing is sent twice, $where")
                        }
                    }
                }
            }
        }
    }

    /** A record header that names more than a record may hold is no end of the stream. */
    @Test
    fun aRecordOfAnImpossibleSizeIsNoCleanEnd() =
        everyWay { side, chunk ->
            for (version in listOf("TLSv1.2", "TLSv1.3")) {
                for (size in listOf(16_641, 16_693, 16_704, 16_705, 18_432, 65_535)) {
                    val open = open(side, version)
                    val record = ByteArray(5 + size)
                    record[0] = 0x17
                    record[1] = 0x03
                    record[2] = 0x03
                    record[3] = (size shr 8).toByte()
                    record[4] = size.toByte()
                    open.arrive(record, if (chunk == 1) 1_000 else chunk)
                    val (text, failure) = open.readToTheEnd()
                    assertEquals("", text)
                    assertIs<TransportFailure.Tls>(failure, "$side, $version, $size")
                }
            }
        }

    /** The same header with exactly the room the engine names (a pooled buffer is larger): refused, not handed over as nothing. */
    @Test
    fun aRecordTheNamedRoomCannotHoldIsRefused() {
        for (side in Side.entries) {
            val engine = open(side, "TLSv1.3").ours
            val record =
                ByteArray(5 + 16_693).also {
                    it[0] = 0x17
                    it[1] = 0x03
                    it[2] = 0x03
                    it[3] = (16_693 shr 8).toByte()
                    it[4] = 16_693.toByte()
                }
            val refused =
                assertFailsWith<TransportException> {
                    TlsEngineSteps(engine).openRecords(ByteBuffer.wrap(record), ByteBuffer.allocate(engine.session.applicationBufferSize))
                }
            assertIs<TransportFailure.Tls>(refused.failure)
        }
    }

    private companion object {
        const val HELLO_REQUEST = 0
        const val CLIENT_HELLO = 1
        const val SERVER_HELLO = 2
        const val ENCRYPTED_EXTENSIONS = 8
        const val CERTIFICATE = 11
        const val CERTIFICATE_REQUEST = 13

        /** A handshake message of [type] with four empty bytes, sealed by this engine's own record layer (tcp/build.gradle.kts opens the package). */
        fun SSLEngine.handshakeMessage(type: Int): ByteArray {
            val context = javaClass.getDeclaredField("conContext").apply { isAccessible = true }.get(this)
            val output =
                context.javaClass
                    .getDeclaredField("outputRecord")
                    .apply { isAccessible = true }
                    .get(context)
            val encode =
                output.javaClass.getDeclaredMethod("encodeHandshake", ByteArray::class.java, Int::class.java, Int::class.java)
            encode.isAccessible = true
            val message = byteArrayOf(type.toByte(), 0, 0, 4, 0, 0, 0, 0)
            encode.invoke(output, message, 0, message.size)
            return seal(this, "")
        }
    }
}
