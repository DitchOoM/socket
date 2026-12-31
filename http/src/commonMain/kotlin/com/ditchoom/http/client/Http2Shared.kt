@file:OptIn(
    com.ditchoom.io.InternalIoApi::class,
    ExperimentalSansIoApi::class,
    InternalHttpApi::class,
    InternalSocketApi::class,
    com.ditchoom.sansio.InternalSansIoApi::class,
)

package com.ditchoom.http.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.BegunCall
import com.ditchoom.http.CallEvents
import com.ditchoom.http.ClientConnection
import com.ditchoom.http.ConnectionStanding
import com.ditchoom.http.ContentLengthMismatch
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.FieldHiding
import com.ditchoom.http.FieldNotAllowed
import com.ditchoom.http.HttpCalls
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.LaneStart
import com.ditchoom.http.MessageContent
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestUnfinished
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.Scheme
import com.ditchoom.http.UnreadableContentLength
import com.ditchoom.http.Unsupported
import com.ditchoom.http.UploadTap
import com.ditchoom.http.h2.ConnectNotSupported
import com.ditchoom.http.h2.ConnectionSpecificField
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.H2Settings
import com.ditchoom.http.h2.H2Stream
import com.ditchoom.http.h2.Http2Protocol
import com.ditchoom.http.h2.Http2Session
import com.ditchoom.http.h2.client.Http2NotOpened
import com.ditchoom.http.h2.client.http2NotOpened
import com.ditchoom.io.Begins
import com.ditchoom.io.Droppable
import com.ditchoom.io.letGo
import com.ditchoom.io.startOwed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LengthMismatch
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.LinkMoves
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Probe
import com.ditchoom.sansio.ProtocolSession
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.after
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LastSaid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * One pooled HTTP/2 connection: the same recorded session a replay plays ([Http2Session]), and the calls the pool begins on it. A call
 * holds a place of the session from the moment the lane may open its stream until its last event; one that finds every stream running
 * waits here, in order, with no place, and takes one when a stream ends.
 */
internal class Http2Shared(
    private val transport: Transport,
    settings: H2Settings,
    scheme: Scheme,
    replaying: Replaying,
    watch: HttpWatch,
    private val hiding: FieldHiding,
    /** How long the server may owe answers and say nothing at all before a call that gives up on it makes the connection suspect. */
    quietFor: Duration,
    /** The server demands HTTP/1.1 for this origin. Said on the lane, before the calls it cost hear their end. */
    private val http11Required: () -> Unit,
) : ClientConnection {
    private val protocol = Http2Session(settings, scheme, transport.memory, watch, hiding)
    private val client = protocol.client
    private val session = Session(Watched(), replaying)
    private val now = AtomicReference<ConnectionStanding>(ConnectionStanding.Open)

    /** Of the last time it was suspect: complete once it is not. In place before the standing says suspect. */
    private val sign = AtomicReference(Job().also { it.complete() })

    /** What callers ask of the lane other than a call's own place: taken at its next flush. */
    private val asks = Channel<Ask>(Channel.UNLIMITED)
    private val up = CompletableDeferred<Outcome<Unit, Http2NotOpened>>()
    private val pump = AtomicReference<Job>(Job().also { it.complete() })
    private val machined = AtomicReference<Machined>(Machined.Never)

    // Lane only: the calls waiting for a stream, oldest first, and the requests whose head never left when the link ended.
    private val waiting = ArrayDeque<Call>()
    private val lineQuiet = LineQuiet(quietFor)
    private var unsent: List<RequestUnfinished> = emptyList()

    private val quiet = Quiet(quietFor)
    private var asking: Asking = Asking.May

    // The time of the lane's turn.
    private var turnAt = Nanos(0)

    // Lane only: streams whose response is whole while their request content is not. Nobody writes the rest, so they are reset.
    private val halfDone = ArrayList<H2Stream>()

    // Lane only: the calls some of whose request may still be on its way into the link, and how far the link was when last heard of.
    private val leaving = ArrayList<Call>()
    private var takenBefore = 0L

    init {
        session.watchMoves(Departures())
    }

    /**
     * What the link takes, told to the calls it is of. A link takes bytes in the order they were written, so a call's bytes get nearer with
     * every byte before them and are gone when the link is past the last of them; what stands behind a call's last byte is not its own.
     */
    private inner class Departures : LinkMoves {
        // The response side is told by the frames of each stream; other calls' bytes are nobody's sign of life.
        override fun arrived() = Unit

        override fun outlived() = last.say(Unit)

        override fun left(
            written: Long,
            taken: Long,
        ) {
            val before = takenBefore
            takenBefore = taken
            for (i in leaving.indices.reversed()) if (leaving[i].departed(written, before, taken)) leaving.removeAt(i)
        }
    }

    private sealed interface Ask {
        /** The session had no place for the call: it waits for one. */
        class Waits(
            val call: Call,
        ) : Ask

        class Leaves(
            val call: Call,
        ) : Ask

        object Goodbye : Ask
    }

    override val version: HttpVersion get() = HttpVersion.Http2

    override val standing: ConnectionStanding get() = now.load()

    override suspend fun awaitSign() = sign.load().join()

    /** Said when nothing new is to begin here any more. */
    private val last = LastSaid<Unit>()

    override fun whenOutlived(then: () -> Unit) = last.whenSaid { then() }

    private val room = ServersRoom()

    override fun peersTime(now: Nanos): Nanos = Nanos(room.serversTime(now.raw))

    override fun givesRoom(): Boolean = room.isGiven()

    /**
     * Runs the connection in [scope] until its link ends; answers once the link is up, or why it never was.
     *
     * Its run always begins, also in a pump that was cancelled before its first turn: it is what gives back what the connection holds. A
     * transport whose link is up already [holds] that link, which is closed when no run took it.
     */
    suspend fun open(
        scope: CoroutineScope,
        dispatcher: CoroutineDispatcher,
        holds: Droppable,
    ): Outcome<Unit, Http2NotOpened> {
        var last: Failure = End.WeFinished
        pump.store(
            scope.startOwed(holds, pumpOf(dispatcher), Begins.Always, work = {
                try {
                    last = session.runOn(transport).last
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    last = End.Threw(t)
                }
            }) { over(last) },
        )
        return up.await()
    }

    private fun over(end: Failure) {
        // A link that reached the machine ended it, and the machine gave its memory back then. No link did: it is given back here.
        if (machined.load() === Machined.Never) protocol.neverRan(end, transport.clock.now())
        stands(ConnectionStanding.Ended(end))
        up.complete(Outcome.failed(http2NotOpened(end)))
        asks.close()
        while (true) {
            val ask = asks.tryReceive().getOrNull() ?: break
            if (ask is Ask.Waits) ask.call.refused(NOT_PROCESSED)
        }
    }

    override fun begin(
        request: RequestHead,
        content: MessageContent,
        events: CallEvents,
    ): BegunCall {
        val call = Call(request, content, events)
        call.takePlace()
        return call
    }

    override fun letGo(lent: ReadBuffer) = session.letGo(lent)

    override suspend fun drain() {
        ask(Ask.Goodbye)
        session.close(Duration.INFINITE, EndCode.None)
        pump.load().join()
    }

    override fun abort() {
        session.close(Duration.ZERO, EndCode.None)
        // A dial under way has no link to abort: it ends with its coroutine.
        if (!up.isCompleted) pump.load().cancel()
    }

    override suspend fun awaitEnd(): Failure {
        pump.load().join()
        return when (val s = standing) {
            is ConnectionStanding.Ended -> s.why
            ConnectionStanding.Open, is ConnectionStanding.Suspect, ConnectionStanding.Draining -> End.WeFinished
        }
    }

    private fun ask(ask: Ask): Boolean {
        if (asks.trySend(ask).isFailure) return false
        session.laneWake.wake()
        return true
    }

    override fun toString(): String = "Http2Shared($standing)"

    // ── the lane ─────────────────────────────────────────────────────────────────────────────────────────────────

    private fun stand() {
        if (client.readiness() !== LaneStart.Closed) return
        val said = client.verdict(End.WeFinished)
        if (said is End.PeerClosed && said.code == H2Code.Http11Required) http11Required()
        takesNoMore()
    }

    private fun takesNoMore() {
        when (now.load()) {
            ConnectionStanding.Open, is ConnectionStanding.Suspect -> stands(ConnectionStanding.Draining)
            ConnectionStanding.Draining, is ConnectionStanding.Ended -> Unit
        }
    }

    // The lane alone moves it, until the lane is over.
    private fun stands(next: ConnectionStanding) {
        if (next is ConnectionStanding.Suspect) sign.store(Job())
        val was = now.exchange(next)
        if (was is ConnectionStanding.Suspect) sign.load().complete()
    }

    /**
     * A call gives up on the server at [at]: when that said nothing for too long, it is asked for a sign of life, and nothing is lent until
     * then. It is asked once until it sends a response's frame again, or [ASK_AGAIN] has passed ([Asking]). Not while nothing it sends is
     * read: its answer would not be either.
     */
    private fun gaveUp(at: Nanos) {
        if (!givesRoom()) return
        if (!asking.mayAsk(at) || !quiet.isTooLong(at)) return
        askForSign(at)
    }

    /**
     * Calls wait for a stream and the server says nothing: no limit of theirs runs, and those that have the streams may have none, so the
     * connection itself asks whether the server is there. The waiting calls stay: they go on with its answer, or elsewhere without one.
     */
    private fun askForTheLine(at: Nanos) {
        if (waiting.isEmpty() || !givesRoom() || !asking.mayAsk(at) || at.raw < lineQuiet.tooLongAt.raw) return
        askForSign(at)
    }

    private fun askForSign(at: Nanos) {
        when (now.load()) {
            ConnectionStanding.Open -> {
                asking = Asking.Asked(at)
                stands(ConnectionStanding.Suspect(at.after(client.waitForSign(WORTH_WAITING))))
                protocol.probe(session, at)
            }
            is ConnectionStanding.Suspect, ConnectionStanding.Draining, is ConnectionStanding.Ended -> Unit
        }
    }

    /** Octets of any kind are a sign of life; only a response's frames allow another PING ([answeredSome]). */
    private fun heard(at: Nanos) {
        quiet.heard(at)
        lineQuiet.from(at)
        when (now.load()) {
            is ConnectionStanding.Suspect -> stands(ConnectionStanding.Open)
            ConnectionStanding.Open, ConnectionStanding.Draining, is ConnectionStanding.Ended -> Unit
        }
    }

    private fun answeredSome() {
        asking = Asking.May
    }

    private fun takeAsks(at: Nanos) {
        while (true) {
            when (val ask = asks.tryReceive().getOrNull() ?: return) {
                is Ask.Waits -> lineUp(ask.call)
                is Ask.Leaves -> ask.call.givenUp(at)
                Ask.Goodbye -> protocol.goodbye(session)
            }
        }
    }

    /** The link is over, and its machine: nothing is asked of that any more. */
    private fun dropAsks() {
        while (true) {
            when (val ask = asks.tryReceive().getOrNull() ?: return) {
                is Ask.Waits -> waiting.addLast(ask.call)
                is Ask.Leaves -> ask.call.refused(NOT_PROCESSED)
                Ask.Goodbye -> Unit
            }
        }
    }

    /**
     * The oldest waiting call goes on when a stream is free: one a turn, since taking its place wakes the next turn. On a suspect connection
     * none goes on, and once that is not worth waiting for they are refused, so that they go to another.
     */
    private fun admit(at: Nanos) {
        if (waiting.isEmpty()) return
        when (val stands = now.load()) {
            ConnectionStanding.Open -> Unit
            is ConnectionStanding.Suspect -> return if (at.raw >= stands.worthWaiting.raw) refuseWaiting() else Unit
            ConnectionStanding.Draining, is ConnectionStanding.Ended -> return refuseWaiting()
        }
        when (client.readiness()) {
            LaneStart.Started -> waiting.removeFirst().takeAsHead()
            LaneStart.Busy -> Unit
            LaneStart.Closed -> refuseWaiting()
        }
    }

    private fun lineUp(call: Call) {
        if (waiting.isEmpty()) lineQuiet.from(turnAt)
        waiting.addLast(call)
    }

    /** [next], and no later than the time the calls that wait leave a suspect connection, or ask an open one whether its server is there. */
    private fun orUntilTheyLeave(next: Next): Next {
        if (waiting.isEmpty()) return next
        return when (val stands = now.load()) {
            is ConnectionStanding.Suspect -> protocol.noLaterThan(session, next, turnAt, stands.worthWaiting)
            // While this side holds the server back nothing is due: the next turn is the one that gives it room.
            ConnectionStanding.Open ->
                if (givesRoom()) protocol.noLaterThan(session, next, turnAt, asking.notBefore(lineQuiet.tooLongAt)) else next
            ConnectionStanding.Draining, is ConnectionStanding.Ended -> next
        }
    }

    private fun refuseWaiting() {
        while (waiting.isNotEmpty()) waiting.removeFirst().refused(NOT_PROCESSED)
    }

    /** The recorded protocol's session with the calls' waiting line in front of its machine. */
    private inner class Watched : ProtocolSession by protocol {
        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine {
            machined.store(Machined.Once)
            return Lane(protocol.machine(session, link))
        }
    }

    /**
     * How long the server has said nothing while it owed an answer, added up since its last word: time in which no call ran is not its
     * silence. Calls that give up one after another do not start it again, so a dead path is noticed however short their own deadlines are.
     * Lane only.
     */
    private class Quiet(
        limit: Duration,
    ) {
        private val most = limit.inWholeNanoseconds

        /** How many answers it owes, since when at least one, and how long it owed some before that. */
        private var owed = 0
        private var since = 0L
        private var before = 0L

        fun heard(now: Nanos) {
            before = 0
            since = now.raw
        }

        fun asked(now: Nanos) {
            if (owed++ == 0) since = now.raw
        }

        /** An answer is whole, or nobody waits for it any more. */
        fun settled(now: Nanos) {
            if (--owed == 0) before += now.raw - since
        }

        fun isTooLong(now: Nanos): Boolean = before + (if (owed == 0) 0 else now.raw - since) >= most
    }

    /** Since when the server says nothing while calls wait for a stream: from the first of them, or its last word if that is later. Lane only. */
    private class LineQuiet(
        private val limit: Duration,
    ) {
        private var since = Nanos(0)

        fun from(at: Nanos) {
            since = at
        }

        val tooLongAt: Nanos get() = since.after(limit)
    }

    /**
     * Whether the server may be asked for a sign of life: one PING until it sends HEADERS or DATA again, and then no sooner than
     * [ASK_AGAIN] after the PING that was sent. The first keeps a server that counts the PINGs that come with none of its own response
     * frames between (and ends the connection for more than a few: ENHANCE_YOUR_CALM, GOAWAY "too_many_pings") from ending a connection
     * that is well; the second keeps a path that died after an answered PING from carrying calls until the connection's lifetime ends.
     */
    private sealed interface Asking {
        fun mayAsk(at: Nanos): Boolean

        /** [time], or when it may be asked again if that is later. */
        fun notBefore(time: Nanos): Nanos

        object May : Asking {
            override fun mayAsk(at: Nanos): Boolean = true

            override fun notBefore(time: Nanos): Nanos = time
        }

        /** The PING of [since] was sent, and no HEADERS or DATA came since. */
        class Asked(
            private val since: Nanos,
        ) : Asking {
            override fun mayAsk(at: Nanos): Boolean = at.raw - since.raw >= ASK_AGAIN.inWholeNanoseconds

            override fun notBefore(time: Nanos): Nanos = Nanos(maxOf(time.raw, since.after(ASK_AGAIN).raw))
        }
    }

    /** Whether a link ever reached the connection's machine, which is made with its memory and gives it back at a link's end. */
    private sealed interface Machined {
        object Never : Machined

        object Once : Machined
    }

    private inner class Lane(
        private val inner: Machine,
    ) : Machine,
        Probe {
        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            turnAt = now
            if (input.bytes.hasRemaining()) heard(now)
            val want = inner.onBytes(input, mark, now)
            stand()
            return want
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            turnAt = now
            // No window says this: an unread answer fills its own stream's and no other ([H2Client]).
            room.look(out, now)
            if (!up.isCompleted) up.complete(Outcome.Ok)
            takeAsks(now)
            while (halfDone.isNotEmpty()) protocol.cancel(session, halfDone.removeAt(halfDone.lastIndex))
            admit(now)
            askForTheLine(now)
            val next = inner.onFlush(out, now)
            stand()
            return orUntilTheyLeave(next)
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) {
            turnAt = now
            takesNoMore()
            unsent = client.unfinished().filterIsInstance<RequestUnfinished.NotSent>()
            inner.onEnd(end, now)
            dropAsks()
            refuseWaiting()
        }

        override fun probe(now: Nanos): Unit = protocol.probe(session, now)
    }

    /** Where one call is. Lane only. */
    private sealed interface Phase {
        /** Waiting for a stream, or a place of a call that came by itself not run yet. */
        object Placing : Phase

        /** Taken from the head of the waiting line, its place not run yet: when it finds no stream it goes back to the head. */
        object Admitted : Phase

        object Running : Phase

        object Over : Phase
    }

    private inner class Call(
        private val request: RequestHead,
        private val content: MessageContent,
        private val events: CallEvents,
    ) : Op(),
        BegunCall,
        MessageContent,
        ResponseEvents<ReceivedHead> {
        private var seq = Seq(0)
        private var stream = H2Stream(0)
        private var phase: Phase = Phase.Placing
        private var headHeard = false
        private val outlet: Outward = if (content === MessageContent.None) Outward.Nothing else Outward.Content(UploadTap(session, hiding))

        override fun wrote(bytes: Int) = wroteSome()

        private fun wroteSome() {
            if (outlet is Outward.Content && outlet.wroteSome()) leaving.add(this)
        }

        /** The output holds [written] bytes, of which the link took [taken], [before] of them when last told. True once nothing is left to tell. */
        fun departed(
            written: Long,
            before: Long,
            taken: Long,
        ): Boolean {
            if (phase != Phase.Running || outlet !is Outward.Content) return true
            val lastByteAt = outlet.lastByteAt(written)
            if (taken > before && lastByteAt > before) events.requestMoved()
            if (taken < lastByteAt || !outlet.finished) return false
            events.requestLeft()
            return true
        }

        /** The call at the head of the waiting line takes the place a stream freed. */
        fun takeAsHead() {
            phase = Phase.Admitted
            takePlace()
        }

        /** Takes a place for the call and gives it to the lane, or waits for one, or is refused by a connection that is over. */
        fun takePlace() {
            session.reserve(
                this,
                full = { if (!ask(Ask.Waits(this))) refused(NOT_PROCESSED) },
                ended = { refused(NOT_PROCESSED) },
            ) { place ->
                seq = place
                session.submit(place).let { }
            }
        }

        override fun contentReady() = session.laneWake.wake()

        // A connection that is over has told the call its end, or is about to.
        override fun leave() = ask(Ask.Leaves(this)).let { }

        /** The caller left: a running stream is reset, one still waiting never starts. */
        fun givenUp(at: Nanos) {
            when (phase) {
                Phase.Running -> {
                    // Before the caller hears its end: its next call must not find this connection open.
                    gaveUp(at)
                    protocol.cancel(session, stream)
                }
                // Waiting for a stream, or its place is taken and not run yet: [run] then only gives the place back.
                Phase.Placing, Phase.Admitted -> {
                    // The server owes something and nothing came: a call that never ran is as good a witness as one that did.
                    gaveUp(at)
                    // It owes a stream: the line may be empty from here on, and nobody else would ask.
                    askForTheLine(at)
                    waiting.remove(this).let { }
                    refused(NOT_PROCESSED)
                }
                Phase.Over -> Unit
            }
        }

        fun refused(why: Failure) {
            if (phase == Phase.Over) return
            phase = Phase.Over
            events.notProcessed(why)
        }

        override fun save(into: CallBuilder) =
            HttpCalls.describe(into, Http2Protocol.SEND, request, content !== MessageContent.None, hiding)

        override fun run(now: Nanos) {
            turnAt = now
            if (phase == Phase.Over) return passOver()
            // Only a call the line gave a place goes back to its head: one that came by itself is the newest and goes to the end.
            val fromHead = phase == Phase.Admitted
            phase = Phase.Placing
            when (this@Http2Shared.now.load()) {
                ConnectionStanding.Open, ConnectionStanding.Draining, is ConnectionStanding.Ended -> Unit
                is ConnectionStanding.Suspect -> {
                    // It became so since this call took its place: it waits with the others for what comes of it.
                    passOver()
                    return line(fromHead)
                }
            }
            if (!fromHead && waiting.isNotEmpty()) {
                // A stream freed since the line last looked is the line's, not the newcomer's.
                passOver()
                lineUp(this)
                return session.laneWake.wake()
            }
            val why =
                try {
                    client.send(request, if (content === MessageContent.None) content else this, this).fold(
                        { opened ->
                            stream = opened
                            phase = Phase.Running
                            quiet.asked(now)
                            return events.started()
                        },
                        {
                            // Lost the stream to another call since it was free: a call from the head is first in line for the next.
                            passOver()
                            return line(fromHead)
                        },
                        { NOT_PROCESSED },
                    )
                } catch (e: ConnectionSpecificField) {
                    FieldNotAllowed(e.name)
                } catch (_: ConnectNotSupported) {
                    Unsupported(HttpVersion.Http2)
                } catch (e: ContentLengthMismatch) {
                    lengthFailure(e)
                }
            passOver()
            refused(why)
        }

        private fun giveBackPlace() = session.settle(seq, DONE).let { }

        /** The place of a call that asked nothing of the machine goes back: a replay asks nothing for it either. */
        private fun passOver() = session.giveBack(seq).let { }

        private fun line(fromHead: Boolean) = if (fromHead) waiting.addFirst(this) else lineUp(this)

        override fun settled(outcome: OpResult) = Unit

        /** The session ended with the place still held: the machine told a running call its end; this one never ran. */
        override fun ended(end: Failure) = refused(NOT_PROCESSED)

        // ── the stream's events ──────────────────────────────────────────────────────────────────────────────────

        override fun head(response: ReceivedHead) {
            headHeard = true
            answeredSome()
            events.head(response)
        }

        override fun piece(content: ByteSegments) {
            answeredSome()
            events.piece(content)
        }

        override fun ended(
            end: End,
            trailers: Fields,
        ) {
            if (phase == Phase.Over) return
            phase = Phase.Over
            if (outlet is Outward.Content) leaving.remove(this).let { }
            quiet.settled(turnAt)
            if (end == End.PeerFinished) answeredSome()
            // Before the caller hears it: what it does next must not find a connection that takes no more calls.
            stand()
            // The place first, so the caller's next call finds it free.
            giveBackPlace()
            if (end == End.PeerFinished && outlet is Outward.Content && !outlet.finished) {
                halfDone.add(stream)
                session.laneWake.wake()
            }
            if (!headHeard && neverActedOn(end)) events.notProcessed(NotProcessed(codeOf(end))) else events.ended(end, trailers)
            if (waiting.isNotEmpty()) session.laneWake.wake()
        }

        // REFUSED_STREAM, sent or implied by a GOAWAY below the stream (RFC 9113 section 8.7), or a head that never left.
        private fun neverActedOn(end: End): Boolean =
            (end is End.PeerReset && end.code == H2Code.RefusedStream) || unsent.any { it.id == stream.id.toLong() }

        override fun writeTo(out: ContentOutlet) {
            // A caller that is gone writes no more; the reset that ends the stream is on its way.
            if (phase != Phase.Running || outlet !is Outward.Content || outlet.finished) return
            content.writeTo(outlet.over(out, seq))
            if (outlet.finished) wroteSome()
        }
    }

    /** What a call sends after its head. Lane only. */
    private sealed interface Outward {
        object Nothing : Outward

        /** The connection's outlet, seen through: whether the content was finished. */
        class Content(
            private val tap: UploadTap,
        ) : Outward,
            ContentOutlet {
            var finished = false
                private set
            private var to: ContentOutlet = tap

            private var place: Place = Place.Nowhere
            private var placedAt = 0L

            /** More of the content is in the output. True the first time. */
            fun wroteSome(): Boolean {
                val isFirst = place === Place.Nowhere
                place = Place.InThisFlush
                return isFirst
            }

            /** Where the last byte written so far stands in the output, of which [written] bytes exist. */
            fun lastByteAt(written: Long): Long {
                if (place === Place.InThisFlush) {
                    place = Place.Known
                    placedAt = written
                }
                return placedAt
            }

            fun over(
                out: ContentOutlet,
                seq: Seq,
            ): ContentOutlet {
                to = tap.over(out, seq)
                return this
            }

            override fun piece(piece: ByteSegments): Put = to.piece(piece)

            override fun finish(trailers: Fields): Put {
                val put = to.finish(trailers)
                if (put == Put.Taken) finished = true
                return put
            }
        }
    }

    /** Where the last byte of a call's content written so far stands in the connection's output. */
    private sealed interface Place {
        /** None of the content was written yet. */
        object Nowhere : Place

        /** Written in the flush under way: the output's length is known once it is over. */
        object InThisFlush : Place

        /** At [Outward.Content]'s own count. */
        object Known : Place
    }

    private companion object {
        val DONE = OpResult(0)

        /**
         * What a new call waits at most for a suspect connection's sign of life, from the PING on: OkHttp's limit for the answer to its
         * PING after a timeout (`DEGRADED_PONG_TIMEOUT_NS`). Long for a round trip, short for a person.
         */
        val WORTH_WAITING = 1.seconds

        /**
         * The least time between two PINGs that no response frame of the server's lies between. The servers that count them allow one per
         * this time, and count a strike for each one that comes sooner (three strikes end the connection with ENHANCE_YOUR_CALM and
         * the debug data "too_many_pings"), read from their sources:
         * - grpc-go (`internal/transport/http2_server.go`): `maxPingStrikes = 2`; a PING within `KeepaliveEnforcementPolicy.MinTime`
         *   (default 5 minutes, `defaultKeepalivePolicyMinTime`) of the last strikes; with no stream open and no `PermitWithoutStream`
         *   the interval is 2 hours (`defaultPingTimeout`). The strikes are cleared when the server sends HEADERS or DATA.
         * - grpc-java (`KeepAliveEnforcer`, `NettyServerHandler`): `MAX_PING_STRIKES = 2`; `permitKeepAliveTime` defaults to 5 minutes
         *   (`GrpcUtil.DEFAULT_SERVER_PERMIT_KEEPALIVE_TIME_NANOS`), 2 hours (`IMPLICIT_PERMIT_TIME_NANOS`) without a call outstanding;
         *   `resetCounters` runs when the server sends HEADERS or DATA.
         * - gRPC core (`ping_abuse_policy.cc`): `g_default_max_ping_strikes = 2`, `min_recv_ping_interval_without_data` 5 minutes, and
         *   2 hours when the transport is idle.
         * Servers that do not count them: nginx (`ngx_http_v2_state_ping` answers every PING), Go `net/http2` (only
         * `maxQueuedControlFrames = 10000` queued replies) and Envoy (`max_outbound_control_frames`, default 1000 queued PING, SETTINGS
         * and RST_STREAM frames). The PING goes out before the RST_STREAM of the call that gave up, in one flush: the servers that count
         * the streams open (the "no stream open" rows above) see it while that stream is.
         */
        val ASK_AGAIN = 5.minutes
        val NOT_PROCESSED = NotProcessed(EndCode.None)

        fun codeOf(end: End): EndCode = if (end is End.PeerReset) end.code else EndCode.None
    }
}

/** What content that is not the length its head declares fails with: the two counts, or that the declaration is no count. */
internal fun lengthFailure(why: ContentLengthMismatch): Failure =
    when (why) {
        is ContentLengthMismatch.Counted -> LengthMismatch(why.declared, why.offered)
        is ContentLengthMismatch.Unreadable -> UnreadableContentLength
    }
