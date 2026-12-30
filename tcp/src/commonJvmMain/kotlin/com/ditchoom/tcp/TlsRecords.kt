@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.ReadBuffer.Companion.EMPTY_BUFFER
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.LocalStall
import com.ditchoom.io.Portion
import com.ditchoom.io.chunk.MessageTurn
import com.ditchoom.io.within
import com.ditchoom.sansio.Clock
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.GoodbyeOutcome
import com.ditchoom.transport.PeerProof
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * The TLS record layer over [engine]: seals the caller's bytes into records and sends them, and reads and opens the
 * peer's.
 *
 * One writer at a time seals AND sends ([turn]). The engine numbers each record as it seals it, and the peer
 * opens records in that order, so a record sent ahead of one sealed before it fails the peer's MAC check
 * (`bad_record_mac`) and the peer closes the connection. A write's records also stay together, as a plain write's
 * bytes do. One reader at a time reads and opens ([use]): a record arrives in pieces, and a second reader would
 * take the middle of one.
 */
internal class TlsRecords(
    private val engine: SSLEngine,
    private val rawRead: suspend (CiphertextRoom, Duration) -> Int,
    private val rawWrite: suspend (BaseJvmBuffer, Duration) -> Int,
    /** The connection's clock: bounds a read's wait for room ([OwedAnswers]) and the close_notify of [sendCloseNotify]. */
    private val clock: Clock,
    private val bufferFactory: BufferFactory,
    /**
     * Where a lent read's plaintext goes: a pooled chunk with no handle, the scoped read's until its
     * block is done, then back here through [giveBack]. A fresh 16 KiB buffer per read was 2.8 MB allocated a MiB on
     * Android, and a fifth of its CPU there.
     */
    private val plaintexts: ReadBufferSource,
    /**
     * Room for the ciphertext one read takes: [TcpConfig]'s read size (64 KiB), never less than a record. Several
     * records a read, so a pass opens them all and hands their plaintext over at once: a record-sized buffer cost a read,
     * a pass and a pump hand-off per 16 KiB.
     */
    private val ciphertextBytes: Int,
    /**
     * Where the bytes of a record that has not all arrived wait, and only those bytes: a pool whose smallest buffer is a
     * record's size, not [plaintexts]' 64 KiB. An idle connection holds nothing, and one mid-record holds the part it has.
     */
    private val partials: ReadBufferSource = plaintexts,
    /**
     * How long the answer to a peer's KeyUpdate may take to leave ([answerKeyUpdate]): the connection's write policy, so the
     * answer is bound as every write is. Past it the link ends, as a write that timed out does.
     */
    private val answerWithin: Duration,
    /**
     * Runs the sender of the answers to a peer's KeyUpdate, off the read that found one owed. Its own coroutine on the IO threads,
     * as a close's goodbye runs: it ends when the answers are out, or fails (a closed link, [answerWithin]); nobody joins it.
     */
    private val startAnswer: (suspend () -> Unit) -> Unit = { send -> CoroutineScope(Dispatchers.IO).launch { send() } },
    /** Ends the connection with a reset: a message was cut, and the connection cannot go on without it. */
    private val onCut: () -> Unit = { },
) : TurnsUntilRelease(),
    CiphertextRoom {
    private val owed = OwedAnswers()
    private val steps = TlsEngineSteps(engine, owed)
    private val turn = MessageTurn()

    /**
     * The one wait of what has the [turn], a write, a flight, an answer or an alert ([beginWrite], [writeLeft]): none of them begins before the one ahead is
     * done, so none takes another's bound. What its caller asked for, and since when it counts. Fields, not
     * locals: a write's suspended frame does not grow by them; and of this object, not one of their own: an idle connection keeps 16 B for them.
     */
    private var writeAsked: Duration = Duration.INFINITE
    private var writeBegan = 0L

    /**
     * The buffer a read is opening ciphertext in, from [plaintexts], only while [unwrap] has bytes to open: taken when the
     * bytes arrive ([room]) and settled ([settle]) when the read is done, so a connection waiting for its peer holds none.
     * Touched only under [use].
     */
    private var working: PlatformBuffer? = null

    /**
     * Ciphertext read but not opened yet that no read is working on, in read mode; none when every byte read was opened.
     * After [NextPass.Open] it is a [plaintexts] buffer (whole records may be left in it); after [NextPass.Read] it is only
     * the part of a record that has not all arrived, in a [partials] buffer of that size. Touched only under [use].
     */
    private var held: PlatformBuffer? = null

    /**
     * Whether our direction is still whole: a record that failed (sealing or sending one, a write cut half way or cancelled
     * mid-record, or opening the peer's) makes it [Outbound.Cut], and a close_notify after it would make the cut look like a
     * normal end.
     */
    @Volatile
    private var outbound: Outbound = Outbound.Whole

    /** Where the answer to a peer's KeyUpdate is: at most one is being sent, and any number of requests behind it make one more. */
    private val answering = AtomicReference(Answering.Idle)

    /** What [unwrap]'s next pass starts with; touched only under [use]. */
    private var nextPass = NextPass.Read

    /**
     * The one wait of the read under way, however many passes over the socket it takes: when it began, and how many passes were made since it
     * was over. Fields, not locals: a read's suspended frame does not grow by them. Touched only under [use].
     */
    private var wait = ReadWait.NotBegun
    private var waitBegan = 0L
    private var passesLate = 0

    /**
     * Whether reading failed for good. Set by a read under [use], or by a seal that failed (under [turn]): the engine
     * that fails to seal calls its inbound done too, and a read that took that for the peer's end would answer a clean one.
     */
    private val inbound = AtomicReference<Inbound>(Inbound.Open)

    /** What is known of the peer: nothing until the handshake is done ([shookHands]). */
    @Volatile
    private var peer: PeerProof = PeerProof.None

    /** The handshake with [server] is done. Once, before any reader or writer exists. */
    fun shookHands(server: CheckedServer) {
        peer = server.proof
    }

    /**
     * Encrypts every remaining byte of [plainText] and sends the resulting TLS records, returning the
     * PLAINTEXT bytes consumed, which is what its caller counts and resumes
     * from. The ciphertext each record adds is drained to the wire by [sendRecord]
     * and never surfaces in the count. A record that produces no ciphertext means the engine cannot
     * make progress, so the write fails with why.
     *
     * [timeout] is one bound for all of it, the wait for the writes ahead included, however many records it makes ([beginWrite]).
     */
    suspend fun wrap(
        plainText: BaseJvmBuffer,
        timeout: Duration,
    ): BytesWritten {
        if (!turn.tryTake()) return wrapBehind(plainText, timeout)
        beginWrite(timeout)
        return wrapInTurn(plainText)
    }

    /** [wrap] that waits for its turn: a function of its own, so that the one that need not wait makes no frame for it. */
    private suspend fun wrapBehind(
        plainText: BaseJvmBuffer,
        timeout: Duration,
    ): BytesWritten {
        beginWrite(timeout, behindTheOthers(timeout))
        return wrapInTurn(plainText)
    }

    /**
     * [wrap] with the turn, which it gives back. Its frame is each write's one allocation here, so the loop is written out and the turn given
     * by hand: an inlined function's locals would ride in it across every send, 16 B a write and more.
     */
    private suspend fun wrapInTurn(plainText: BaseJvmBuffer): BytesWritten {
        var plaintextConsumed = 0
        try {
            refuseAfterACut()
            while (plainText.hasRemaining()) {
                val record = sendRecord(plainText)
                plaintextConsumed += record.plaintextConsumed.count
                if (record.ciphertextSent.count == 0) break
            }
            return sealed(plaintextConsumed, plainText)
        } catch (e: Throwable) {
            cutBy(e)
            throw e.afterSending(plaintextConsumed.toLong())
        } finally {
            turn.give()
        }
    }

    /**
     * As [wrap], for a message in several pieces: [pieces] hands each to the function it is given, one after another, and nothing else is
     * sealed until it returns. If it throws, or is cancelled, our direction has no clean end any more, however whole the pieces are that went.
     */
    suspend fun wrapAll(
        timeout: Duration,
        pieces: suspend (suspend (BaseJvmBuffer) -> BytesWritten) -> Unit,
    ) {
        val left = if (turn.tryTake()) timeout else behindTheOthers(timeout)
        try {
            beginWrite(timeout, left)
            refuseAfterACut()
            pieces { sealPiece(it) }
        } catch (e: Throwable) {
            cutBy(e)
            throw e
        } finally {
            turn.give()
        }
    }

    /**
     * As [wrapAll], for a [portion] whose memory its owner may take back while this waits for the turn or the socket: only the sealing itself
     * reads it, in a step of the portion's.
     */
    suspend fun wrapPortion(portion: Portion) {
        if (!turn.tryTake()) turn.take()
        try {
            beginWrite(Duration.INFINITE)
            refuseAfterACut()
            while (portion.begin()) {
                if (sendRecordOf(portion) == 0) throw noMoreSealed()
            }
        } catch (e: Throwable) {
            cutBy(e)
            throw e
        } finally {
            turn.give()
        }
    }

    /** [sendRecord] of the step of [portion] that is under way, which it ends; how many bytes of ciphertext went. */
    private suspend fun sendRecordOf(portion: Portion): Int {
        val lease =
            try {
                plaintexts.takeRaw(engine.session.packetBufferSize.bytes)
            } catch (e: Throwable) {
                portion.rest()
                throw e
            }
        try {
            (lease.unwrapFully() as BaseJvmBuffer).resetForWrite()
            val sealed =
                try {
                    seal(portion.current.unwrapFully() as BaseJvmBuffer, lease.unwrapFully() as BaseJvmBuffer).bytesProduced()
                } finally {
                    portion.rest()
                }
            (lease.unwrapFully() as BaseJvmBuffer).resetForRead()
            sendAll { lease.unwrapFully() as BaseJvmBuffer }
            return sealed
        } finally {
            plaintexts.giveBackRaw(lease)
        }
    }

    /**
     * A message stopped with [e], and nothing can follow it: our direction has no clean end any more. On a connection that stands (its caller
     * left, or its bound passed) the peer would wait for the rest until the app closes, so the connection ends now ([onCut]). One the socket
     * already ended keeps what arrived before, and an engine that is done with our direction has nothing to cut.
     */
    private fun cutBy(e: Throwable) {
        // A write refused after our close_notify cut nothing: our direction ended before it.
        if (outbound !== Outbound.Finished) outbound = Outbound.Cut
        val theSocketEnded = e is TransportException && e.failure !is TransportFailure.Timeout.Write
        if (!theSocketEnded && !engine.isOutboundDone) onCut()
    }

    /** Waits for the turn: what is left of [timeout]. A bound that passed first sent nothing, and the connection goes on. */
    private suspend fun behindTheOthers(timeout: Duration): Duration {
        val left = turn.take(timeout, clock)
        if (left ==
            MessageTurn.PASSED
        ) {
            throw TransportException(TransportFailure.Timeout.Write(timeout, LocalStall.Unsupported, bytesTaken = 0))
        }
        return left
    }

    /** Whether our direction can still say more than an alert. */
    private fun isWhole(): Boolean = outbound !== Outbound.Cut && inbound.get() !is Inbound.Refused

    /** With the turn: a record after a message that is not whole would have the peer read the two as one. After an alert nothing follows. */
    private fun refuseAfterACut() {
        val state = inbound.get()
        if (state is Inbound.Refused) throw state.why
        if (isWhole() || engine.isOutboundDone) return
        throw TransportException(
            TlsFault.IoFailed(TlsIoPhase.Write, PlatformDetail.Text("an earlier write was cut, so nothing can follow it")),
        )
    }

    /** [wrap]'s loop, in the turn [wrapAll] has. */
    private suspend fun sealPiece(piece: BaseJvmBuffer): BytesWritten {
        var plaintextConsumed = 0
        while (piece.hasRemaining()) {
            val record =
                try {
                    sendRecord(piece)
                } catch (passed: TransportException) {
                    throw passed.afterSending(plaintextConsumed.toLong())
                }
            plaintextConsumed += record.plaintextConsumed.count
            if (record.ciphertextSent.count == 0) break
        }
        return sealed(plaintextConsumed, piece)
    }

    /**
     * The [consumed] bytes of [plainText], all of it. Plaintext left: the engine will not seal any more, and the write fails with why
     * ([noMoreSealed]), whatever part of it went: a count short of the message would have its caller go on for ever, or take it for sent.
     */
    private fun sealed(
        consumed: Int,
        plainText: BaseJvmBuffer,
    ): BytesWritten {
        if (plainText.hasRemaining()) throw noMoreSealed()
        return BytesWritten(consumed)
    }

    /**
     * Why the engine seals no more. Our direction is over by our own word only when we said it ([Outbound.Finished]: closeWrite or a goodbye).
     * An engine also ends it by itself: at a record of the peer's it refused, which is the cause every read fails with, and at the peer's
     * close_notify, where that says the peer takes nothing more either (every one before TLS 1.3, RFC 8446 section 6.1; one behind a
     * user_canceled, as the JDK's own `SSLSocket.close` sends it; any to Conscrypt). A write there met a peer that had closed, as on a socket.
     */
    private fun noMoreSealed(): TransportException {
        val seen = inbound.get()
        return when {
            seen is Inbound.Refused -> seen.why
            !engine.isOutboundDone -> steps.sealedNothing()
            outbound === Outbound.Finished -> TransportException(ClosedFault.WriteFinished)
            seen is Inbound.Failed -> seen.why
            engine.isInboundDone -> TransportException(TransportFailure.Closed.BrokenPipe())
            else -> TransportException(ClosedFault.WriteFinished)
        }
    }

    /**
     * What the engine has to send (it asked to wrap), sealed from no plaintext: every record of the flight it has ready,
     * together in one buffer and one write (a server's ServerHello through Finished was one write a record, each a trip
     * through the socket's loop and a packet). [seen] looks at each flight before it goes.
     */
    suspend fun sendHandshake(
        timeout: Duration,
        seen: (ByteBuffer) -> Unit,
    ) {
        turn.holding { sendFlight(timeout, seen) }
    }

    /** [sendHandshake]'s flight, with [turn] held; how many records it sealed. */
    private suspend fun sendFlight(
        timeout: Duration,
        seen: (ByteBuffer) -> Unit = { },
    ): Int {
        // Its own and freed here, not lent: a server answering a thousand handshakes at once would each hold a pooled
        // chunk (64 KiB) for the length of its flight, past what the pool keeps. What the factory made is what is freed,
        // never the storage under it: a factory that counts or hands out by hand sees that free.
        val flight = bufferFactory.allocate((engine.session.packetBufferSize * FLIGHT_RECORDS).bytes)
        beginWrite(timeout)
        try {
            val sealed = storage(flight)
            val empty = emptyPlainText()
            val packet = engine.session.packetBufferSize
            var records = 0
            do {
                val produced = seal(empty, sealed).bytesProduced()
                if (produced > 0) records++
            } while (produced > 0 &&
                engine.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_WRAP &&
                sealed.byteBuffer.remaining() >= packet
            )
            sealed.resetForRead()
            if (!sealed.hasRemaining() && engine.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                throw steps.handshakeStuck("wrap", SSLEngineResult.HandshakeStatus.NEED_WRAP)
            }
            seen(sealed.byteBuffer)
            sendAll { sealed }
            return records
        } finally {
            flight.freeNativeMemory()
        }
    }

    /**
     * Sends the alert the engine made as it failed the handshake, or at a record of the peer's; nothing follows it. JSSE first throws again
     * what its check threw, and has the alert ready after that; Conscrypt says NEED_WRAP nowhere for one it holds. So the engine is asked
     * until it has nothing, at most once more than it throws. [timeout] is one bound for all it sends, from its turn on ([beginWrite]).
     */
    suspend fun sendLastAlert(timeout: Duration = Duration.INFINITE) {
        turn.holding { sendLastAlertInTurn(timeout) }
    }

    /**
     * The peer's record is longer than any may be, and the engine was not asked: [sendLastAlert] says record_overflow (RFC 8446 section 5.2)
     * in its place. Only while alerts go out in the clear; no engine seals an alert it did not make.
     */
    fun refuseTooLong() {
        lastWord = LastWord.RecordOverflow
    }

    /** Whether the last alert is ours to write and not the engine's. */
    val speaksForTheEngine: Boolean get() = lastWord == LastWord.RecordOverflow

    /** Whose alert [sendLastAlert] sends. */
    private enum class LastWord { TheEngines, RecordOverflow }

    /** Set by the handshake's one coroutine, before it sends the alert. */
    private var lastWord = LastWord.TheEngines

    /** [sendLastAlert] with [turn] held. After a record that was cut half way the peer could not read it: none goes. */
    private suspend fun sendLastAlertInTurn(timeout: Duration) {
        if (outbound === Outbound.Cut) return
        outbound = Outbound.Cut
        beginWrite(timeout)
        val alert = bufferFactory.allocate(engine.session.packetBufferSize.bytes)
        try {
            val sealed = storage(alert)
            if (speaksForTheEngine) {
                sealed.resetForWrite()
                sealed.byteBuffer
                    .putInt(ALERT_RECORD_START)
                    .put(ALERT_LENGTH)
                    .put(ALERT_FATAL)
                    .put(RECORD_OVERFLOW)
                sealed.resetForRead()
                sendAll { sealed }
                return
            }
            do {
                sealed.resetForWrite()
                try {
                    engine.wrap(emptyPlainText().byteBuffer, sealed.byteBuffer)
                } catch (_: javax.net.ssl.SSLException) {
                    // swallowed-cause-ok: the failure the caller already has, thrown again
                    engine.wrap(emptyPlainText().byteBuffer, sealed.byteBuffer)
                }
                sealed.resetForRead()
                // What the engine had made before it failed (a flight half sealed) goes ahead of the alert.
                val any = sealed.hasRemaining()
                sendAll { sealed }
            } while (any && !engine.isOutboundDone)
        } finally {
            alert.freeNativeMemory()
        }
    }

    /** One engine wrap of [plainText] into [encrypted] (write mode), failures typed and statuses checked. */
    private fun seal(
        plainText: BaseJvmBuffer,
        encrypted: BaseJvmBuffer,
    ): SSLEngineResult {
        val result =
            try {
                engineCall { engine.wrap(plainText.byteBuffer, encrypted.byteBuffer) }
            } catch (e: javax.net.ssl.SSLException) {
                // The engine is done for good in both directions: reads answer this failure, not the clean end its inbound-done would be.
                throw failed(TransportException(tlsFault(e, TlsIoPhase.Write, peer), e))
            } catch (e: TransportException) {
                throw failed(e)
            }
        // A wrap sends what the engine owes ahead of the data: the last of it gone makes room for the reads.
        if (owed.isAny() && engine.handshakeStatus != SSLEngineResult.HandshakeStatus.NEED_WRAP) owed.noneLeft()
        when (checkNotNull(result.status)) {
            SSLEngineResult.Status.BUFFER_UNDERFLOW ->
                throw IllegalStateException("SSL Engine Buffer Underflow - wrap")
            SSLEngineResult.Status.BUFFER_OVERFLOW ->
                throw IllegalStateException("SSL Engine Buffer Overflow - wrap")
            SSLEngineResult.Status.CLOSED,
            SSLEngineResult.Status.OK,
            -> Unit
        }
        return result
    }

    /**
     * Our goodbye at a close: close_notify after every record already sealed (a write under way finishes first), or why none.
     * After a failed record only the alert that says why is sent, if it has not left yet. Only a cancellation is thrown: the caller's limit.
     */
    suspend fun sayGoodbye(): GoodbyeOutcome =
        turn.holding {
            if (!isWhole()) {
                sayWhyInTurn(Duration.INFINITE)
                return GoodbyeOutcome.Cut
            }
            try {
                sealCloseNotify(Duration.INFINITE)
            } catch (e: CancellationException) {
                outbound = Outbound.Cut
                throw e
            } catch (_: Throwable) {
                outbound = Outbound.Cut
                GoodbyeOutcome.PeerGone
            }
        }

    /**
     * Ends our direction: seals close_notify after every record already sealed, and sends it. [unwrap] goes on until the peer's.
     * Waits for the writes ahead under their own bounds: a cancel in that wait changes nothing. Then says [atItsTurn], and [limit] counts
     * from there. Past it the answer is [CloseNotifyEnd.AlertCut]: the caller ends the link, and no goodbye follows.
     */
    suspend fun sendCloseNotify(
        limit: Duration,
        atItsTurn: () -> Unit = { },
    ): CloseNotifyEnd {
        turn.take()
        try {
            atItsTurn()
            // A clean end after it would vouch for a message that is not whole ([outbound]).
            if (!isWhole()) return CloseNotifyEnd.WriteCut
            return clock.within(limit, {
                outbound = Outbound.Cut
                CloseNotifyEnd.AlertCut
            }) {
                when (sealCloseNotify(Duration.INFINITE)) {
                    GoodbyeOutcome.Sent -> CloseNotifyEnd.Sent
                    // Nothing was left to send: the alert left earlier (the answer to the peer's own close_notify).
                    else -> CloseNotifyEnd.AlreadySent
                }
            }
        } catch (e: Throwable) {
            outbound = Outbound.Cut
            throw e
        } finally {
            turn.give()
        }
    }

    /**
     * Seals and sends what the engine still has, close_notify last; whether anything was left to send. Only under [turn].
     *
     * `isOutboundDone` alone does not say that close_notify left the engine: Conscrypt on Android 9 and 10 answers true as soon as
     * the alert is made, while the engine still holds it, and drops an answer to the peer's own close_notify when it is told to
     * close after it. So an engine that calls itself done is not told again, and is always asked once for what it holds.
     */
    private suspend fun sealCloseNotify(timeout: Duration): GoodbyeOutcome {
        beginWrite(timeout)
        outbound = Outbound.Finished
        if (!engine.isOutboundDone) engine.closeOutbound()
        val empty = emptyPlainText()
        var outcome: GoodbyeOutcome = GoodbyeOutcome.AlreadySent
        do {
            val sealed = sendRecord(empty).ciphertextSent.count
            if (sealed > 0) outcome = GoodbyeOutcome.Sent
            if (sealed == 0 && !engine.isOutboundDone) throw steps.sealedNothing()
        } while (!engine.isOutboundDone)
        return outcome
    }

    /**
     * The peer asked for a KeyUpdate of ours and no write has answered it. Taken here, never sent here: a read does not wait for
     * the socket, until the engine holds as many answers as it may ([awaitAnswersOut]). One sender at a time sends them; a request
     * that comes while it works is one more turn of it.
     */
    private fun owesAnAnswer() {
        while (true) {
            when (answering.get()) {
                Answering.Idle ->
                    if (answering.compareAndSet(Answering.Idle, Answering.Sending)) {
                        startAnswer { answerKeyUpdate() }
                        return
                    }
                Answering.Sending -> if (answering.compareAndSet(Answering.Sending, Answering.SendingAndOwed)) return
                Answering.SendingAndOwed -> return
            }
        }
    }

    /**
     * Sends the answers the engine has to send, in [turn] like any write: a record sealed after another is sent after it, so
     * an answer never passes a write's records, and a write that sealed the KeyUpdate first (the engine puts it ahead of the data)
     * leaves nothing here to do. A failure ends our direction (the record may be half out), as a failed write does; the link's own
     * end is told by the writes and reads that meet it.
     */
    private suspend fun answerKeyUpdate() {
        try {
            while (true) {
                var more = false
                turn.holding {
                    // Whatever the engine has to send, if anything: a write may have sent it first, and Conscrypt holds it outside its status.
                    if (!isReleased && isWhole() && !engine.isOutboundDone) {
                        more = sendFlight(answerWithin) > 0 && engine.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_WRAP
                    } else {
                        owed.noneLeft()
                    }
                }
                if (more) continue
                if (answering.compareAndSet(Answering.Sending, Answering.Idle)) return
                answering.compareAndSet(Answering.SendingAndOwed, Answering.Sending)
            }
        } catch (e: Throwable) {
            cutBy(e)
            answering.set(Answering.Idle)
            owed.noneLeft()
            if (e is CancellationException) throw e
        }
    }

    /** What is left of the read's one wait of [timeout], at each pass: none once it is over, and the read ends when it goes on with none. */
    private fun leftOf(timeout: Duration): Duration {
        if (timeout.isInfinite()) return timeout
        if (wait == ReadWait.NotBegun) {
            wait = ReadWait.Begun
            waitBegan = clock.now().raw
            return timeout
        }
        val left = timeout - (clock.now().raw - waitBegan).nanoseconds
        if (left.isPositive()) return left
        if (++passesLate > PASSES_LATE) throw TransportException(TransportFailure.Timeout.Read(timeout, LocalStall.Unsupported))
        return Duration.ZERO
    }

    /**
     * Waits, within what is left of the read's own [timeout], until the engine's answers left; what was read stays for the next read if it runs out.
     * When none of them can leave any more, the engine is told that our direction is over, so it keeps no further ones.
     */
    private suspend fun awaitAnswersOut(timeout: Duration) {
        if (isReleased || !isWhole() || engine.isOutboundDone) {
            // An engine that calls itself done may still hold an alert (the answer to the peer's close_notify): told to close, it drops it.
            if (!engine.isOutboundDone) engine.closeOutbound()
            owed.noneLeft()
            return
        }
        clock.within(leftOf(timeout), { throw TransportException(TransportFailure.Timeout.Read(timeout, LocalStall.Unsupported)) }) {
            owed.awaitRoom()
        }
    }

    /**
     * Seals at most one TLS record from [plainText] (none for a handshake message) and writes all of
     * its ciphertext through [rawWrite], within what is left of the write's bound ([beginWrite]). Only under [turn].
     */
    private suspend fun sendRecord(plainText: BaseJvmBuffer): SentRecord {
        // Borrowed from the pool the reads use, not allocated: a fresh zero-filled 16 KiB native segment per record was a
        // tenth of an echo's CPU on each end, and no connection holds one between writes.
        // The lease goes back, never the unwrapped storage it names (a pooled run is a wrapper over its storage). Only the lease
        // is kept across the write's suspension, the storage is named again where it is used: a second local live across a
        // suspension is a second field in the continuation of every send (8 B a send).
        val lease = plaintexts.takeRaw(engine.session.packetBufferSize.bytes)
        (lease.unwrapFully() as BaseJvmBuffer).resetForWrite()
        try {
            val result = seal(plainText, lease.unwrapFully() as BaseJvmBuffer)
            (lease.unwrapFully() as BaseJvmBuffer).resetForRead()
            try {
                sendAll { lease.unwrapFully() as BaseJvmBuffer }
            } catch (passed: TransportException) {
                throw passed.ofPlaintext(result.bytesConsumed())
            }
            return SentRecord(
                plaintextConsumed = BytesWritten(result.bytesConsumed()),
                ciphertextSent = BytesWritten(result.bytesProduced()),
            )
        } finally {
            plaintexts.giveBackRaw(lease)
        }
    }

    /**
     * A write begins whose caller [asked] for this bound, of which [left] is there still: it may have waited for its turn. Whoever has the [turn] calls
     * this first; every step to the socket then has what is left ([sendAll]), so a peer that takes a little at a time does not start the bound again.
     */
    private fun beginWrite(
        asked: Duration,
        left: Duration = asked,
    ) {
        writeAsked = asked
        if (asked.isFinite()) writeBegan = clock.now().raw - (asked - left).inWholeNanoseconds
    }

    /**
     * What the next step to the socket may wait. As a write of plain TCP: whatever the bound, even none ([Duration.ZERO]), every step is made and sends
     * all the socket takes at once, and only a step the socket cannot take at once waits, at most what is left of the bound, which is nothing once it
     * passed: that step's timeout is the write's.
     */
    private fun writeLeft(): Duration {
        if (writeAsked.isInfinite()) return writeAsked
        val left = writeAsked - (clock.now().raw - writeBegan).nanoseconds
        return if (left.isPositive()) left else Duration.ZERO
    }

    /** What the caller hears of [thrown], which a step threw: a timeout names the bound the caller asked for, not the part of it the step had. */
    private fun askedFor(thrown: TransportException): TransportException {
        val passed = thrown.failure
        if (passed !is TransportFailure.Timeout.Write || passed.deadline == writeAsked) return thrown
        return TransportException(TransportFailure.Timeout.Write(writeAsked, passed.localStall, passed.bytesTaken), thrown)
    }

    /** What the caller hears of a record of [plaintext] of its bytes that did not go whole: with any of it out all of them count, for the peer reads none of a part. */
    private fun TransportException.ofPlaintext(plaintext: Int): TransportException {
        val passed = failure
        if (passed !is TransportFailure.Timeout.Write || passed.bytesTaken == 0L) return this
        return TransportException(TransportFailure.Timeout.Write(passed.deadline, passed.localStall, plaintext.toLong()), this)
    }

    /** Writes all of [sealed] through [rawWrite], every step within what is left of the bound the holder of the [turn] began. */
    private suspend inline fun sendAll(sealed: () -> BaseJvmBuffer) {
        while (sealed().hasRemaining()) {
            try {
                rawWrite(sealed(), writeLeft()).let { }
            } catch (thrown: TransportException) {
                throw askedFor(thrown)
            }
        }
    }

    /**
     * Ciphertext read past the end of the handshake: [unwrap] opens it before reading more. Called once, by the
     * handshake, before any reader exists.
     */
    fun readAhead(ciphertext: BaseJvmBuffer) {
        if (!ciphertext.hasRemaining()) return
        val lease = plaintexts.takeRaw(maxOf(ciphertext.remaining(), readRoom()).bytes)
        val kept = storage(lease)
        kept.resetForWrite()
        kept.write(ciphertext)
        kept.resetForRead()
        held = lease
        nextPass = NextPass.Open
    }

    /** The room a read puts the ciphertext it takes in: called by [rawRead] once bytes have arrived, never before. */
    override fun room(): BaseJvmBuffer {
        val lease = plaintexts.takeRaw(readRoom().bytes)
        working = lease
        val into = storage(lease)
        into.resetForWrite()
        // The part of a record that came before: the rest of it comes next. It stays owned (held) until it is copied, so a copy
        // that fails leaves it to the close, never lost.
        held?.let { partial ->
            into.write(storage(partial))
            held = null
            partials.giveBackRaw(partial)
        }
        return into
    }

    /**
     * Ends a read's hold on [working]: nothing left in it goes back to the pool; what is left stays in [held], whole
     * records when the engine still has plaintext to hand over ([NextPass.Open]), else only the part of a record that
     * has not all arrived, moved to a buffer that size.
     */
    private fun settle() {
        val lease = working ?: return
        working = null
        val buffer = storage(lease)
        if (!buffer.hasRemaining() || isReleased || inbound.get() is Inbound.Failed || engine.isInboundDone) {
            plaintexts.giveBackRaw(lease)
            return
        }
        if (nextPass == NextPass.Open) {
            held = lease
            return
        }
        val partial = partials.takeRaw(buffer.remaining().bytes)
        val kept = storage(partial)
        kept.resetForWrite()
        kept.write(buffer)
        kept.resetForRead()
        plaintexts.giveBackRaw(lease)
        held = partial
    }

    /**
     * The connection closed: what is kept goes back to the pool, now, or as the read in flight ends its turn ([use]).
     */
    fun release() {
        releaseHeld()
        owed.noneLeft()
    }

    /** What waits in [held] goes back to the pool it came from. Only under [use]. */
    override fun free() {
        val lease = held ?: return
        held = null
        (if (nextPass == NextPass.Open) plaintexts else partials).giveBackRaw(lease)
    }

    /**
     * The next application data the peer sent, or [EMPTY_BUFFER] after its close_notify. A stream that ends without one
     * fails with [TransportFailure.Closed.EndUnconfirmed] once what came before was returned, and so does every read after.
     * The bytes are a pooled chunk lent to the read, which hands it to [giveBack] once it is done with it.
     *
     * [timeout] is one wait in all: a record that comes in parts, one with no data and a message of the peer's TLS (a ticket, a KeyUpdate)
     * do not begin it again. What is at the socket when it is over is still taken, and what is not a whole record yet waits for the next read.
     */
    suspend fun unwrap(timeout: Duration): ReadBuffer {
        // [TurnsUntilRelease.use] is inlined into this one frame: a suspend frame of its own cost every read about 80 B.
        use<Nothing>(released = { return if (isOver()) EMPTY_BUFFER else throw TransportException(ClosedFault.Closed) }) {
            wait = ReadWait.NotBegun
            passesLate = 0
            try {
                if (isOver()) return EMPTY_BUFFER
                // Loop until we produce application data. TLS 1.3 may send post-handshake
                // messages (e.g. NewSessionTicket) that unwrap to 0 application bytes.
                // We must retry rather than returning empty, which callers treat as EOF.
                untilReturned {
                    // What the last pass left is the part of a record, kept small; the read waits holding only that,
                    // and takes its room ([room]) when the bytes are there.
                    settle()
                    if (steps.mustWaitForAnswers()) awaitAnswersOut(timeout)
                    when (nextPass) {
                        NextPass.Read -> {
                            readInto(timeout)
                        }
                        NextPass.Open -> {
                            nextPass = NextPass.Read
                            working = held
                            held = null
                        }
                    }
                    val opened = open()
                    if (opened != null) return opened
                }
            } finally {
                settle()
            }
        }
    }

    /** Whether the peer's close_notify was opened: it sends nothing more, and may keep the connection open waiting for ours. Throws why reads failed. */
    private fun isOver(): Boolean {
        // Before the engine is asked: one that failed calls its inbound done too.
        when (val state = inbound.get()) {
            is Inbound.Failed -> throw state.why
            Inbound.Open -> return engine.isInboundDone
        }
    }

    /**
     * One pass of the engine over [working] (read mode; none is an empty one): the plaintext it opened, or null when it
     * opened none and needs more ciphertext (the part of a record, or a post-handshake message with no application bytes).
     * Reads nothing: the plaintext's buffer is taken here, and goes back at once when there is none.
     */
    private fun open(): ReadBuffer? {
        val ciphertext = working?.let { storage(it) } ?: emptyPlainText()
        val plain = plaintexts.takeRaw(engine.session.applicationBufferSize.bytes)
        val plainTextReadBuffer = plain.unwrapFully() as BaseJvmBuffer
        try {
            val opened =
                try {
                    steps.openRecords(ciphertext.byteBuffer, plainTextReadBuffer.byteBuffer)
                } catch (e: javax.net.ssl.SSLException) {
                    // The engine made the alert that says why (none for an alert of the peer's own): it goes out off the read.
                    val why = TransportException(tlsFault(e, TlsIoPhase.Read, peer), e)
                    if (inbound.compareAndSet(Inbound.Open, Inbound.Refused(why))) startAnswer { sayWhy() }
                    return beforeTheFailure(plain, why)
                } catch (e: TransportException) {
                    outbound = Outbound.Cut
                    return beforeTheFailure(plain, failed(e))
                }
            if (plainTextReadBuffer.position() > 0) peer = peer.opened()
            // A KeyUpdate that asks for ours leaves the engine with a record to send. A writer's next wrap sends it ahead of its data,
            // but a connection that only reads has none: the answer goes out here, off the read (see [answerKeyUpdate]).
            if (steps.asked == SSLEngineResult.HandshakeStatus.NEED_WRAP && !engine.isOutboundDone) owesAnAnswer()
            when (opened) {
                Opened.MoreAfterThis -> {
                    nextPass = NextPass.Open
                    return handOver(plain)
                }
                // The records left are opened once the answers are out: the loop in [unwrap] waits for it.
                Opened.AnswersOwed -> {
                    nextPass = NextPass.Open
                    if (plainTextReadBuffer.position() > 0) return handOver(plain)
                }
                // Records the engine did not open (it stops at a close) are the next pass's, not a part of one.
                Opened.PeerClosed -> {
                    if (ciphertext.byteBuffer.hasRemaining()) nextPass = NextPass.Open
                    return handOver(plain)
                }
                Opened.TooLong -> {
                    outbound = Outbound.Cut
                    throw failed(steps.recordTooLarge())
                }
                // The rest of a record comes with the next read; what opened so far is the caller's now.
                Opened.PartOfRecord, Opened.Taken -> Unit
            }
            if (plainTextReadBuffer.position() > 0) return handOver(plain)
            giveBack(plain)
            return null
        } catch (e: Throwable) {
            giveBack(plain)
            throw e
        }
    }

    /**
     * Reads ciphertext into [working] (made by [room] once the bytes have arrived), and leaves it in read mode, whether or
     * not the read failed. Only while the peer's close_notify has not come, so the connection's end is a truncation.
     */
    private suspend inline fun readInto(timeout: Duration) {
        val read =
            try {
                rawRead(this, leftOf(timeout))
            } catch (thrown: TransportException) {
                val passed = thrown.failure
                // The socket names the part of the wait it was given; the caller is told the wait it asked for.
                if (passed is TransportFailure.Timeout.Read && passed.deadline != timeout) {
                    throw TransportException(TransportFailure.Timeout.Read(timeout, passed.localStall), thrown)
                }
                if (thrown.failure !is TransportFailure.Closed.EndOfStream) throw thrown
                throw failed(TransportException(TransportFailure.Closed.EndUnconfirmed))
            } finally {
                working?.let { storage(it).resetForRead() }
            }
        if (read < 1) throw failed(TransportException(TransportFailure.Closed.EndUnconfirmed))
    }

    /**
     * The connection failed with [why] at a record: what the records before it brought ([plain]) is the caller's first, and the next
     * read fails. With nothing before it this read does.
     */
    private fun beforeTheFailure(
        plain: PlatformBuffer,
        why: TransportException,
    ): ReadBuffer {
        if ((plain.unwrapFully() as BaseJvmBuffer).position() == 0) throw why
        return handOver(plain)
    }

    /** Tells the peer why its record failed: as every write, in [turn] and bound by [answerWithin]. Its failure is the link's, told by the reads. */
    private suspend fun sayWhy() = turn.holding { sayWhyInTurn(answerWithin) }

    private suspend fun sayWhyInTurn(timeout: Duration) {
        if (inbound.get() !is Inbound.Refused) return
        try {
            sendLastAlertInTurn(timeout)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // swallowed-cause-ok: the peer is gone, or takes nothing more; what ended the connection is what its record failed with
        }
    }

    /** [why], which every later read fails with as well. */
    private fun failed(why: TransportException): TransportException = why.also { inbound.compareAndSet(Inbound.Open, Inbound.Failed(it)) }

    /** Where [unwrap] starts a pass: reading when every byte read was opened, opening when the engine may hold more. */
    private enum class NextPass { Read, Open }

    /** Where the answer to a peer's KeyUpdate is ([answering]). */
    private enum class Answering {
        Idle,
        Sending,
        SendingAndOwed,
    }

    /** Whether our direction is still whole ([outbound]), and whether we ended it: its engine calls it done for the peer's close_notify too. */
    private enum class Outbound { Whole, Finished, Cut }

    /** Whether the read under way has begun to wait ([wait]): one whose bytes are there at its first look asks the clock once at most. */
    private enum class ReadWait { NotBegun, Begun }

    /** The peer's direction: open (or ended by its close_notify, which the engine knows), or failed. */
    private sealed interface Inbound {
        data object Open : Inbound

        open class Failed(
            val why: TransportException,
        ) : Inbound

        /** The engine refused a record of the peer's, which ends both directions: what is left to send is its alert. */
        class Refused(
            why: TransportException,
        ) : Failed(why)
    }

    /** One TLS record: the caller's bytes it sealed, and the encrypted bytes it put on the wire. */
    private class SentRecord(
        val plaintextConsumed: BytesWritten,
        val ciphertextSent: BytesWritten,
    )

    /** What the connection's ciphertext buffer holds: [ciphertextBytes], or a whole record when that is more. */
    private fun readRoom(): Int = maxOf(engine.session.packetBufferSize, ciphertextBytes)

    /** The storage a lease from [plaintexts] or [partials] names: never what goes back to the pool, which is the lease. */
    private fun storage(lease: PlatformBuffer): BaseJvmBuffer = lease.unwrapFully() as BaseJvmBuffer

    /** [plain] in read mode; none at all when it holds nothing (the stream ended), [plain] then back in the pool. */
    private fun handOver(plain: PlatformBuffer): ReadBuffer {
        plain.resetForRead()
        if (plain.hasRemaining()) return plain
        giveBack(plain)
        return EMPTY_BUFFER
    }

    /** A buffer [unwrap] returned, once its read is done with it, back to the pool for the next read. Once for each. */
    fun giveBack(bytes: ReadBuffer) {
        if (bytes !== EMPTY_BUFFER) plaintexts.giveBackRaw(bytes as PlatformBuffer)
    }
}

/**
 * How many more passes a read whose wait is over makes over a socket that has bytes for each and yields no data: enough for a record that is
 * there in parts, and an end to a peer that sends records of nothing without a pause.
 */
private const val PASSES_LATE = 16

/** An alert record in the clear (RFC 8446 sections 5.1 and 6): type alert, version 3.3 and the length's first byte; its second; fatal; which. */
private const val ALERT_RECORD_START = 0x15030300
private const val ALERT_LENGTH: Byte = 2
private const val ALERT_FATAL: Byte = 2
private const val RECORD_OVERFLOW: Byte = 22

/** [pass] again and again, until it returns from the function it is written in. */
private inline fun untilReturned(pass: () -> Unit): Nothing {
    while (true) pass()
}

internal fun emptyPlainText(): BaseJvmBuffer = EMPTY_BUFFER.unwrapFully() as BaseJvmBuffer

/** The handshake flight [TlsRecords.sendHandshake] gathers is at most this many records long before it is written. */
private const val FLIGHT_RECORDS = 2

/** How the close_notify of [TlsRecords.sendCloseNotify] ended. */
internal sealed interface CloseNotifyEnd {
    /** It went out, after every record sealed before it. */
    data object Sent : CloseNotifyEnd

    /** Nothing was left in the engine to send: the peer already has the alert. */
    data object AlreadySent : CloseNotifyEnd

    /** The limit passed with the alert partly out: the peer may hold part of a record. */
    data object AlertCut : CloseNotifyEnd

    /** A write before it failed or was cancelled with a part of its bytes out: nothing was sent, and nothing may say the stream is whole. */
    data object WriteCut : CloseNotifyEnd
}
