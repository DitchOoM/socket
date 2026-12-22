@file:OptIn(ExperimentalSansIoApi::class, InternalHttpApi::class)

package com.ditchoom.http.client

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
import com.ditchoom.http.LengthMismatch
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
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.LinkAttempt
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration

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
) : ClientConnection {
    private val protocol = Http2Session(settings, scheme, transport.memory, watch, hiding)
    private val client = protocol.client
    private val session = Session(Watched(), replaying)
    private val now = AtomicReference<ConnectionStanding>(ConnectionStanding.Open)

    /** What callers ask of the lane other than a call's own place: taken at its next flush. */
    private val asks = Channel<Ask>(Channel.UNLIMITED)
    private val up = CompletableDeferred<Outcome<Unit>>()
    private val pump = AtomicReference<Job>(Job().also { it.complete() })
    private val machined = AtomicReference<Machined>(Machined.Never)

    // Lane only: the calls waiting for a stream, oldest first, and the requests whose head never left when the link ended.
    private val waiting = ArrayDeque<Call>()
    private var unsent: List<RequestUnfinished> = emptyList()

    // Lane only: streams whose response is whole while their request content is not. Nobody writes the rest, so they are reset.
    private val halfDone = ArrayList<H2Stream>()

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

    /**
     * Runs the connection in [scope] until its link ends; answers once the link is up, or why it never was.
     *
     * Its pump always runs, also when it was cancelled before it started: it is what gives back what the connection holds. A transport
     * whose link is up already comes with [drop], which closes that link when no run took it (the session ended before its first run),
     * for a cancelled pump as well.
     */
    suspend fun open(
        scope: CoroutineScope,
        dispatcher: CoroutineDispatcher,
        drop: suspend () -> Unit,
    ): Outcome<Unit> {
        pump.store(
            scope.launch(pumpOf(dispatcher), CoroutineStart.ATOMIC) {
                try {
                    run()
                } finally {
                    drop()
                }
            },
        )
        return up.await()
    }

    private suspend fun run() {
        var end: Failure = End.WeFinished
        try {
            end = session.runOn(transport).last
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            end = End.Threw(t)
        } finally {
            // A link that reached the machine ended it, and the machine gave its memory back then. No link did: it is given back here.
            if (machined.load() === Machined.Never) client.onEnd(end, transport.clock.now())
            now.store(ConnectionStanding.Ended(end))
            up.complete(Outcome.failed(end))
            asks.close()
            while (true) {
                val ask = asks.tryReceive().getOrNull() ?: break
                if (ask is Ask.Waits) ask.call.refused(NOT_PROCESSED)
            }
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
            ConnectionStanding.Open, ConnectionStanding.Draining -> End.WeFinished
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
        if (client.readiness() === LaneStart.Closed) now.compareAndSet(ConnectionStanding.Open, ConnectionStanding.Draining).let { }
    }

    private fun takeAsks() {
        while (true) {
            when (val ask = asks.tryReceive().getOrNull() ?: return) {
                is Ask.Waits -> waiting.addLast(ask.call)
                is Ask.Leaves -> ask.call.cancelled()
                Ask.Goodbye -> client.close()
            }
        }
    }

    /** The oldest waiting call goes on when a stream is free: one a turn, since taking its place wakes the next turn. */
    private fun admit() {
        if (waiting.isEmpty()) return
        when (client.readiness()) {
            LaneStart.Started -> waiting.removeFirst().takePlace()
            LaneStart.Busy -> Unit
            LaneStart.Closed -> refuseWaiting()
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
            val want = inner.onBytes(input, mark, now)
            stand()
            return want
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            if (!up.isCompleted) up.complete(Outcome.Ok)
            takeAsks()
            while (halfDone.isNotEmpty()) client.cancel(halfDone.removeAt(halfDone.lastIndex))
            admit()
            val next = inner.onFlush(out, now)
            stand()
            return next
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) {
            this@Http2Shared.now.compareAndSet(ConnectionStanding.Open, ConnectionStanding.Draining).let { }
            unsent = client.unfinished().filterIsInstance<RequestUnfinished.NotSent>()
            inner.onEnd(end, now)
            takeAsks()
            refuseWaiting()
        }

        override fun probe(now: Nanos): Unit = client.probe(now)
    }

    /** Where one call is. Lane only. */
    private sealed interface Phase {
        /** Waiting for a stream, or its place not run yet. */
        object Placing : Phase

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
        fun cancelled() {
            when (phase) {
                Phase.Running -> client.cancel(stream)
                // Waiting for a stream, or its place is taken and not run yet: [run] then only gives the place back.
                Phase.Placing -> {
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
            if (phase == Phase.Over) return giveBackPlace()
            val why =
                try {
                    client.send(request, if (content === MessageContent.None) content else this, this).fold(
                        { opened ->
                            stream = opened
                            phase = Phase.Running
                            return events.started()
                        },
                        {
                            // Lost the stream to another call since it was free: first in line for the next.
                            giveBackPlace()
                            return waiting.addFirst(this)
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
            giveBackPlace()
            refused(why)
        }

        private fun giveBackPlace() = session.settle(seq, DONE).let { }

        override fun settled(outcome: OpResult) = Unit

        /** The session ended with the place still held: the machine told a running call its end; this one never ran. */
        override fun ended(end: Failure) = refused(NOT_PROCESSED)

        // ── the stream's events ──────────────────────────────────────────────────────────────────────────────────

        override fun head(response: ReceivedHead) {
            headHeard = true
            events.head(response)
        }

        override fun piece(content: ByteSegments) = events.piece(content)

        override fun ended(
            end: End,
            trailers: Fields,
        ) {
            if (phase == Phase.Over) return
            phase = Phase.Over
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
            if (phase == Phase.Running && outlet is Outward.Content) content.writeTo(outlet.over(out, seq))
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

    private companion object {
        val DONE = OpResult(0)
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
