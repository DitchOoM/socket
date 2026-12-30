@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Abandoned
import com.ditchoom.sansio.Arrived
import com.ditchoom.sansio.BytesSent
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.CallsTaken
import com.ditchoom.sansio.CloseAsked
import com.ditchoom.sansio.CloseSeen
import com.ditchoom.sansio.DialAnswered
import com.ditchoom.sansio.Due
import com.ditchoom.sansio.Fate
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.FlushBegan
import com.ditchoom.sansio.FlushEnded
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.Handed
import com.ditchoom.sansio.HoldsBytes
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.Lack
import com.ditchoom.sansio.LayerEvent
import com.ditchoom.sansio.Leaving
import com.ditchoom.sansio.LinkAnswered
import com.ditchoom.sansio.LinkEnded
import com.ditchoom.sansio.LinkFact
import com.ditchoom.sansio.LinkNumber
import com.ditchoom.sansio.LinkOpened
import com.ditchoom.sansio.MessageHandled
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OfflinePassBegan
import com.ditchoom.sansio.OfflinePassEnded
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.QueuedCancel
import com.ditchoom.sansio.QueuedCancelled
import com.ditchoom.sansio.RandomSource
import com.ditchoom.sansio.RandomUsed
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.ReadsStarved
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.RecordedConnection
import com.ditchoom.sansio.RecordedUpload
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Recording
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.RedialDecided
import com.ditchoom.sansio.Released
import com.ditchoom.sansio.ReplayAnswer
import com.ditchoom.sansio.ReplayFact
import com.ditchoom.sansio.ReplayInput
import com.ditchoom.sansio.Replayable
import com.ditchoom.sansio.ReplayedPlace
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Reserved
import com.ditchoom.sansio.RoomGiven
import com.ditchoom.sansio.SentBytes
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.StoreAnswered
import com.ditchoom.sansio.StorePlace
import com.ditchoom.sansio.Submitted
import com.ditchoom.sansio.TakenPlaces
import com.ditchoom.sansio.UploadEnded
import com.ditchoom.sansio.UploadRefused
import com.ditchoom.sansio.UploadSent
import com.ditchoom.sansio.Wanted
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/** The most room a replayed turn of output is given: a recorded room past it (a file may say anything) is played as this. */
private const val MAX_ROOM = 8 * 1024 * 1024

/**
 * Plays a recording read from a file ([ReadBack.Replayable]) on virtual time: the dials are answered, and bytes, turns,
 * calls, cancels, releases and link ends come to the new code at the times they were recorded, on one thread, with nothing
 * sleeping. What the machines answer is compared with what the recording says they answered ([Played.result]).
 *
 * The recording is not consumed: play it again as often as you like. [Played.close] gives back what the replay took. Time
 * stops at the last recorded input; say [tail] to let it go on, so a session that waits to redial does, and finds nobody
 * to answer ([ReplayResult.Stuck]).
 *
 * @throws ReplayRefused.OtherMachine when a connection of the recording speaks a protocol other than [protocol]'s.
 */
public fun play(
    recording: ReadBack.Replayable,
    protocol: Protocol,
    memory: BufferFactory = BufferFactory.managed(),
    tail: Duration = Duration.ZERO,
): Played {
    for (protocolOf in recording.connections.protocols()) {
        if (protocolOf != protocol.name) throw ReplayRefused.OtherMachine(protocolOf, protocol.name)
    }
    return play(recording.recorder.recording(), protocol, memory, tail)
}

/**
 * Plays a file whose connections may speak different protocols, on virtual time as [play] does: each connection of the file is played
 * by the protocol [protocolOf] makes for it (from its [RecordedConnection]: its protocol name and where it went), so a caller that
 * decodes a file picks the protocol of each connection by its name and may keep what it knows of the connection in it.
 */
public fun play(
    recording: ReadBack.Replayable,
    protocolOf: (RecordedConnection) -> Protocol,
    memory: BufferFactory = BufferFactory.managed(),
    tail: Duration = Duration.ZERO,
): Played = Playing(recording.recorder.recording(), ProtocolPlayer { at -> protocolOf(recording.connections.of(at)) }, memory, tail).run()

/** Plays what [recording] holds, as [play] does a file; the machine is not checked (it was made here, by the protocol's own code). */
public fun play(
    recording: Recording<out Replayable>,
    protocol: Protocol,
    memory: BufferFactory = BufferFactory.managed(),
    tail: Duration = Duration.ZERO,
): Played = Playing(recording, ProtocolPlayer(protocol), memory, tail).run()

/** One replay: the lanes (one per recorded session), the clock they share, and what differs. */
private class Playing(
    private val recording: Recording<out Replayable>,
    private val player: ProtocolPlayer,
    private val memory: BufferFactory,
    private val tail: Duration,
) {
    private val facts = recording.all.filter { it.fact is ReplayFact }
    private val first = facts.firstOrNull()?.at ?: Nanos(0)
    private val clock = VirtualClock(first)
    private val replayed: Recorder<FromStart> = Recorder(budget(), WhenFull.Stop)
    private val replaying =
        Replaying.of(
            replayed,
            clock,
            memory,
            if (facts.any {
                    it.fact is BytesSent
                }
            ) {
                SentBytes.Keep
            } else {
                SentBytes.Checksum
            },
        )
    private val lanes = LinkedHashMap<String, Lane>()
    private val differences = ArrayList<Difference>()
    private val deliveredInputs = ArrayList<Int>()
    private val misfitInputs = ArrayList<Int>()
    private var refused = false

    /** The fact the step under way plays: where a draw the recording does not hold is told. */
    private var stepping = 0

    /** Which input a fact is: the number of the inputs up to and including it, per fact. */
    private val numbered = IntArray(facts.size)

    private sealed interface Asked {
        object Nothing : Asked

        class Later(
            val close: CloseAsked,
        ) : Asked
    }

    /** Whether the recording says what each turn took: one of an older format does not, and what came during a turn is played before it. */
    private val saysTaken = facts.any { it.fact is CallsTaken } || facts.none { it.fact is Submitted }

    /** Whether the recording says in which order the machine took calls, and in which turn it saw what other threads did. */
    private val saysOrder = Lack.CallOrder !in recording.lacks
    private val saysSightings = Lack.Sightings !in recording.lacks
    private val order = RecordedOrder(facts)

    /** The facts inside a turn that were played with it, before their own place came. */
    private val playedEarly = BooleanArray(facts.size)

    private enum class Kind { Differs, Stuck }

    private class Difference(
        val order: Int,
        val at: Nanos,
        val input: Int,
        val what: String,
        val session: Where.Session,
        val recorded: String,
        val played: String,
        val kind: Kind,
    )

    private inner class Lane(
        val at: Where.Session,
    ) {
        val session: Session = player.session(at, Draws(at), decided(at))

        /** The dials of the new code that were over and that no fact of the recording has answered yet, in order. */
        val over = ArrayDeque<Failure>()

        /** The dials that a close gave up. */
        val gaveUp = ArrayList<() -> Unit>()
        val transport =
            VirtualTransport(clock, memory).also {
                it.replaying = replaying
                it.dialOver = over::addLast
                // A dial that a close gives up is over where the recording says so: what the app did in between came before.
                it.givesUp = gaveUp::add
            }
        val run = session.startOn(transport)
        val played: String = session.driven.at.name
        val links = PlayedLinks()

        /** The operations the recording submitted and a later turn or pass took: submitted when it does, in its order. */
        val held = LinkedHashSet<Long>()

        /** Those of [held] whose caller stopped waiting meanwhile. */
        val leavers = HashSet<Long>()

        /** The queued operations that were given up already, where the lane met them. */
        val cancelled = HashSet<Long>()

        /** Places the recording gave out as its session ended: no machine ever saw them. */
        val late = HashSet<Long>()

        /** Closes that no turn of the recording saw: they take effect when the link is over. */
        val unseen = ArrayList<CloseAsked>()

        /** How many submitted operations no turn and no pass has taken. */
        var inbox = 0

        /** A close that waits for the end of what the recording has of this session. */
        var asked: Asked = Asked.Nothing

        val places = HashMap<Long, Forwarding>()

        /** What each replayed call that uploads is offered, by place. */
        val uploads = HashMap<Long, RecordedUpload>()

        /** How many steps (pieces, then the end) of each call's upload are queued to be offered, and how many the recording has reached. */
        val queued = HashMap<Long, Int>()
        val reached = HashMap<Long, Int>()
        val answers = ArrayList<Pair<Int, ReplayAnswer>>()
    }

    /** What the reconnect plan of [at] said, in order. */
    private fun decided(at: Where.Session): List<ReconnectDecision> =
        facts
            .map { it.fact }
            .filterIsInstance<RedialDecided>()
            .filter { it.at == at }
            .map { it.decision }

    /** The random values the recording holds for [at], in the order drawn: what the machine of the replay draws from. */
    @OptIn(InternalSansIoApi::class)
    private inner class Draws(
        at: Where.Session,
    ) : RandomSource {
        private val recorded = facts.withIndex().filter { (_, r) -> r.fact is RandomUsed && (r.fact as RandomUsed).at == at }
        private var next = 0

        override fun nextInt(): Int = drawn("an int (4 B)", none = { 0 }) { held -> intOf(held) }

        private fun intOf(held: RandomUsed): Int {
            if (held.size != Int.SIZE_BYTES) {
                differ(stepping, "a draw of ${held.size} B", "an int (4 B)")
                return 0
            }
            val buffer = memory.allocate(Int.SIZE_BYTES.bytes)
            try {
                held.writeTo(buffer)
                buffer.resetForRead()
                return buffer.readInt()
            } finally {
                buffer.freeNativeMemory()
            }
        }

        override fun fill(buffer: WriteBuffer) {
            val room = buffer.remaining()
            drawn("a draw of $room B", none = { pad(buffer, room) }) { held -> fillFrom(held, buffer, room) }
        }

        private fun fillFrom(
            held: RandomUsed,
            buffer: WriteBuffer,
            room: Int,
        ) {
            if (held.size != room) differ(stepping, "a draw of ${held.size} B", "a draw of $room B")
            val copy = memory.allocate(maxOf(held.size, 1).bytes)
            try {
                held.writeTo(copy)
                copy.resetForRead()
                val n = minOf(held.size, room)
                buffer.write(copy, 0, n)
                pad(buffer, room - n)
            } finally {
                copy.freeNativeMemory()
            }
        }

        private fun pad(
            buffer: WriteBuffer,
            n: Int,
        ) {
            for (i in 0 until n) buffer.writeByte(0)
        }

        /** What [held] makes of the next recorded draw; [none] (after the difference is told) when the recording holds no more. */
        private inline fun <T> drawn(
            asked: String,
            none: () -> T,
            held: (RandomUsed) -> T,
        ): T {
            if (next >= recorded.size) {
                differ(stepping, "no further draw", asked)
                return none()
            }
            return held(recorded[next++].value.fact as RandomUsed)
        }
    }

    private fun budget(): ByteCount {
        var bytes = 0L
        var count = 0L
        for (r in recording.all) {
            count++
            val f = r.fact
            if (f is HoldsBytes) bytes += f.held.inWholeBytes
        }
        // The new code may answer more than the old: room for twice as much, and a floor, so a first difference does not cut the replay's record.
        return (2 * (count * Recorder.ENTRY_BYTES + bytes) + 1.MiB.inWholeBytes).bytes
    }

    fun run(): Played {
        var inputs = 0
        for ((n, r) in facts.withIndex()) {
            if (r.fact is ReplayInput) inputs++
            numbered[n] = inputs
        }
        var i = 0
        try {
            while (i < facts.size) i = next(i)
            for (lane in lanes.values) {
                val asked = lane.asked
                if (asked is Asked.Later) lane.session.close(asked.close.within, asked.close.code)
                // The recorded session was cancelled before its dial was over: nothing says so but that nothing follows.
                for (dial in lane.gaveUp) dial()
            }
        } finally {
            for (lane in lanes.values) {
                lane.links.dispose()
                for (u in lane.uploads.values) u.close()
            }
        }
        val last = facts.lastOrNull()?.at ?: Nanos(0)
        // Time goes on after the last input, as far as the test says: a session that waits to redial may dial, and nobody answers.
        if (tail > Duration.ZERO) clock.advanceTo(Nanos(last.raw + tail.inWholeNanoseconds))
        compareAnswers()
        waitingDials()
        return Played(
            result(),
            numbered.lastOrNull() ?: 0,
            deliveredInputs.size,
            (last.raw - first.raw).nanoseconds,
            recording.handed,
            player.answers(),
            replayed,
            lanes.values.associate { it.played to it.at },
        )
    }

    // ── walking the recording ────────────────────────────────────────────────────────────────────────────────────────

    /** Plays what starts at [i]; answers where the next begins. */
    private fun next(i: Int): Int {
        if (playedEarly[i]) return i + 1
        val r = facts[i]
        return when (val f = r.fact as ReplayFact) {
            is ReplayAnswer -> {
                lane(f.at, r.at).answers.add(i to f)
                i + 1
            }
            is Arrived -> {
                // What the app did while the bytes were being read comes after them: a piece it let go of was kept by that read.
                tellAgain(i) { it is Wanted && it.isOf(f) }
                step(i) { arrive(i, f) }
                i + 1
            }
            is FlushBegan -> {
                flush(i, f)
                i + 1
            }
            is LinkEnded -> {
                tellAgain(i) { it.at == f.at && (it is DialAnswered || it is LinkFact && it !is Released) }
                step(i) { execute(i) }
                i + 1
            }
            is OfflinePassBegan -> {
                tellAgain(i) { it.at == f.at && it is OfflinePassEnded }
                step(i) { execute(i) }
                i + 1
            }
            is DialAnswered -> {
                // The answer may end the session, and with it every place, before this returns: until the session is seen to go on.
                tellAgain(i) { it.at == f.at && (it is LinkOpened || it is OfflinePassBegan) }
                step(i) { execute(i) }
                i + 1
            }
            else -> {
                step(i) { execute(i) }
                i + 1
            }
        }
    }

    /**
     * What the protocol told its recording while the lane call at [i] was under way, up to the fact that [ends] it, is told again before it; and
     * what the lane saw in that call of what other threads did, where the recording says when it saw it. So does a caller that left in that
     * call and was in time leave before it: the lane had not come to its place, and here the call runs through at once.
     */
    private inline fun tellAgain(
        i: Int,
        ends: (ReplayFact) -> Boolean,
    ) {
        val at = (facts[i].fact as ReplayFact).at
        for (j in i + 1..order.lastOf(at)) {
            val f = facts[j].fact as ReplayFact
            if (ends(f)) return
            if (f.at == at && (f is LayerEvent || saysSightings && isSeenByNow(f) || f is Leaving && leftInTime(j, f))) {
                playEarly(j)
            }
        }
    }

    /** Plays the fact at [index] before its own place comes, once: a fact that another brought with it is not played again. */
    private fun playEarly(index: Int) {
        if (playedEarly[index]) return
        playedEarly[index] = true
        step(index) { execute(index) }
    }

    /** Whether [f] is something the lane saw, of a thing the replay's machine has already: what it makes and is given back in one call comes after. */
    @OptIn(InternalSansIoApi::class)
    private fun isSeenByNow(f: ReplayFact): Boolean =
        when (f) {
            is StoreAnswered -> true
            is MessageHandled -> lanes[f.at.name]?.session?.hasPlaced(f.ring, Seq(f.seq)) == true
            is Released -> lanes[f.at.name]?.links?.any(f.link)?.knows(f.credit) == true
            else -> false
        }

    /** Whether the last answer the recording holds for the link that ended at [index] was a turn that aborted. */
    private fun abortedBefore(
        index: Int,
        ended: LinkEnded,
    ): Boolean {
        for (j in index - 1 downTo 0) {
            val f = facts[j].fact
            if (f is FlushEnded && f.isOf(ended)) return f.next.fold({ false }, { false }, { false }, { true })
            if (f is Wanted && f.isOf(ended)) return false
        }
        return false
    }

    /** One input: counted, and a failure of the new code to take it is a difference, never a crash of the replay. */
    private inline fun step(
        index: Int,
        body: () -> Unit,
    ) {
        refused = false
        stepping = index
        try {
            body()
            if (refused) misfitInputs.add(numbered[index]) else deliveredInputs.add(numbered[index])
        } catch (e: Throwable) {
            misfitInputs.add(numbered[index])
            val f = facts[index].fact as ReplayFact
            differ(index, "${describe(f)} was delivered", "the new code threw ${e::class.simpleName}: ${e.message}")
        }
    }

    private fun lane(
        at: Where.Session,
        time: Nanos,
    ): Lane {
        lanes[at.name]?.let { return it }
        clock.advanceTo(time)
        return Lane(at).also { lanes[at.name] = it }
    }

    @OptIn(InternalSansIoApi::class)
    private fun execute(index: Int) {
        val r = facts[index]
        val f = r.fact as ReplayFact
        val lane = lane(f.at, r.at)
        when (f) {
            is LinkOpened -> {
                clock.advanceTo(f.now)
                dialIfWaiting(lane)
                val held = lane.links.held
                if (held is Held.By) {
                    val end = held.link.ended ?: return refuse(index, "link opened", "the last link is not over")
                    if (!player.wraps(lane.session)) return refuse(index, "link opened", "the last link is not over")
                    // One dial of the session, two links: the protocol's own transport goes on to the next when it hears how this one ended.
                    held.link.answer(end)
                }
                if (lane.transport.waiting == 0) return refuse(index, "link opened", "no dial is waiting")
                lane.links.open(f.link, lane.transport.takeReplayLink(lane.links.credits), f.now)
            }
            is LinkEnded -> {
                closeUnseen(lane)
                clock.advanceTo(f.now)
                val link = lane.links.up(f.link) ?: return refuse(index, "link ended with ${f.end}", "no link is open")
                val ours = link.ended
                when {
                    // The end the pump makes of a machine's abort: the replay made it already, when the new code aborted.
                    ours != null -> if ("$ours" != "${f.end}") differ(index, "link ended with ${f.end}", "link ended with $ours")
                    f.end is End.WeReset &&
                        abortedBefore(index, f) ->
                        refuse(index, "link ended with ${f.end}: the machine aborted", "the machine did not abort")
                    else -> link.end(f.end, f.now)
                }
                // The session left this link before it ended, so no dial is answered with its end: what still runs it hears it now.
                if (!lane.links.isHeld(f.link)) link.answer(f.end)
            }
            is DialAnswered -> {
                closeUnseen(lane)
                clock.advanceTo(f.now)
                dialAnswered(index, lane, f)
            }
            is Reserved -> {
                clock.advanceTo(r.at)
                val place = Forwarding()
                when (lane.session.replayReserve(Seq(f.seq), place)) {
                    ReplayedPlace.Given -> lane.places[f.seq] = place
                    ReplayedPlace.Taken -> refuse(index, "place ${f.seq} reserved", "the session is full, or the place is not free")
                    ReplayedPlace.Ended ->
                        if (saysOrder && !order.isTaken(f.at, f.seq)) {
                            lane.late += f.seq
                        } else {
                            refuse(index, "place ${f.seq} reserved", "the session has ended")
                        }
                }
            }
            is Submitted -> {
                clock.advanceTo(r.at)
                if (f.seq in lane.late) return
                val place = lane.places[f.seq] ?: return refuse(index, "call at place ${f.seq}", "no place was reserved")
                val isAsked = !saysOrder || order.isTaken(f.at, f.seq)
                if (isAsked && f.call === CallParts.None) {
                    return stuck(index, "the call at place ${f.seq} did not say what it was: no player can repeat it")
                }
                val upload = RecordedUpload(lane.session, Seq(f.seq))
                lane.uploads[f.seq] = upload
                place.to = player.again(lane.session, RecordedCall(f.at, Seq(f.seq), f.call.withUpload(upload)))
                if (saysOrder) {
                    // One that neither a turn nor a pass took: no machine ever had it.
                    if (isAsked) lane.held += f.seq
                    return
                }
                val _ = lane.session.submit(Seq(f.seq))
                lane.inbox++
            }
            is Leaving -> {
                clock.advanceTo(r.at)
                leave(index, lane, f)
            }
            is Abandoned -> {
                clock.advanceTo(r.at)
                if (f.seq in lane.late) return
                if (f.seq in lane.held) {
                    lane.leavers += f.seq
                    return
                }
                val settle = lane.session.abandon(Seq(f.seq))
                if (settle.isGone !=
                    f.settle.isGone
                ) {
                    differ(index, "place ${f.seq} abandoned: ${f.settle}", "place ${f.seq} abandoned: $settle")
                }
            }
            is QueuedCancelled -> {
                clock.advanceTo(r.at)
                if (f.seq in lane.late) return
                // One that came too late changed nothing, so there is nothing to do again.
                if (f.cancel == QueuedCancel.Cancelled && f.seq !in lane.held && lane.cancelled.add(f.seq)) {
                    val cancel = lane.session.cancelQueued(Seq(f.seq))
                    if (cancel != f.cancel) differ(index, "place ${f.seq} cancelled: ${f.cancel}", "place ${f.seq} cancelled: $cancel")
                }
            }
            is StoreAnswered -> {
                clock.advanceTo(r.at)
                // Superseded is a fair answer: the recorded one may have been too. What the operation makes of it shows in the pass's answer.
                val _ = lane.session.stored(StorePlace(f.place), f.how)
            }
            is OfflinePassBegan -> {
                clock.advanceTo(f.now)
                if (saysOrder) take(lane, f.places) else lane.inbox -= f.taking
                if (!lane.session.replayOfflinePass(f.now, f.taking)) refuse(index, "an offline pass", "the session has a link, or is over")
            }
            is CloseAsked -> {
                clock.advanceTo(r.at)
                // While the plan waits a close ends the session at once; the recorded one was still ending as the app went on. So it
                // is closed when the recording has nothing more of it.
                when {
                    // A turn of the recording says when it saw it.
                    saysSightings && order.isCloseSeenAfter(f.at, index) -> Unit
                    lane.links.held == Held.Nothing && lane.transport.waiting == 0 -> lane.asked = Asked.Later(f)
                    saysSightings && lane.links.held != Held.Nothing && order.hasTurnBeforeTheLinksEnd(f.at, index) -> lane.unseen += f
                    else -> lane.session.close(f.within, f.code)
                }
            }
            is Released -> {
                clock.advanceTo(r.at)
                val link = lane.links.any(f.link) ?: return refuse(index, "${f.bytes} B released", "no link is open")
                if (!link.release(
                        f.credit,
                        f.bytes,
                    )
                ) {
                    refuse(index, "${f.bytes} B released of credit ${f.credit}", "the machine kept no such credit")
                }
            }
            is UploadSent -> {
                val upload =
                    lane.uploads[f.seq] ?: return refuse(index, "${f.size} B uploaded by place ${f.seq}", "no call was placed there")
                // A step the connection was offered and refused in an earlier turn is queued already: it is taken in this one.
                if (reached(lane, f.seq) >= (lane.queued[f.seq] ?: 0)) {
                    upload.piece(copyOfPiece(f))
                    lane.queued[f.seq] = (lane.queued[f.seq] ?: 0) + 1
                }
            }
            is UploadEnded -> {
                val upload =
                    lane.uploads[f.seq] ?: return refuse(index, "the end of the upload of place ${f.seq}", "no call was placed there")
                if (reached(lane, f.seq) >= (lane.queued[f.seq] ?: 0)) {
                    upload.end(f.trailers)
                    lane.queued[f.seq] = (lane.queued[f.seq] ?: 0) + 1
                }
            }
            is UploadRefused -> {
                val upload =
                    lane.uploads[f.seq] ?: return refuse(index, "step ${f.step} of place ${f.seq} refused", "no call was placed there")
                // The connection was offered step [f.step] now and had no room: the replay offers it now too, from the recording's later facts.
                val steps = stepsOf(f.at, f.seq)
                while ((lane.queued[f.seq] ?: 0) <= f.step) {
                    val next = lane.queued[f.seq] ?: 0
                    val held = steps.getOrElse(next) { null }
                    when (held) {
                        is UploadSent -> upload.piece(copyOfPiece(held))
                        is UploadEnded -> upload.end(held.trailers)
                        // The connection never took it: no byte of it was read, so a piece of the recorded size stands in for it.
                        else -> if (f.size >= 0) upload.piece(blankPiece(f.size)) else upload.end(Fields.Empty)
                    }
                    lane.queued[f.seq] = next + 1
                }
            }
            is MessageHandled -> {
                clock.advanceTo(r.at)
                val settle = player.handled(lane.session, f.ring, Seq(f.seq), f.how)
                // Superseded is a fair answer for a place that went with its link: the recorded one was too late as well.
                if (settle == Settle.Superseded && !lane.session.hasPlaced(f.ring, Seq(f.seq))) {
                    refuse(index, "ring ${f.ring} place ${f.seq} handled as ${f.how}", "the session made no such place")
                }
            }
            // An event of this very session: its protocol's own. A socket's or a datagram's has a session of its own, which no protocol hears.
            is LayerEvent -> player.told(lane.session, f.call)
            is CloseSeen -> lane.session.close(f.within, f.code)
            is RedialDecided, is RandomUsed, is Arrived, is FlushBegan, is RoomGiven, is ReadsStarved, is CallsTaken, is LinkAnswered,
            is ReplayAnswer,
            -> Unit
        }
    }

    private fun closeUnseen(lane: Lane) {
        for (close in lane.unseen) lane.session.close(close.within, close.code)
        lane.unseen.clear()
    }

    /**
     * The recorded caller began to leave: what the lane did until the session answered it may stand in between. When the answer was that it
     * left in time, it had left before any of that; when it was too late, the lane was first, and the answer's own place is right.
     */
    private fun leave(
        index: Int,
        lane: Lane,
        f: Leaving,
    ) {
        if (!leftInTime(index, lane, f)) return
        val at = order.answerOf(index)
        playEarly(at)
    }

    /** Whether the leaving at [index] is to be played where it began: see [leave]. */
    private fun leftInTime(
        index: Int,
        lane: Lane,
        f: Leaving,
    ): Boolean {
        val at = order.answerOf(index)
        if (at < 0 || playedEarly[at]) return false
        return when (val answer = facts[at].fact) {
            is Abandoned -> !answer.settle.isGone
            is QueuedCancelled ->
                answer.cancel == QueuedCancel.Cancelled && f.seq !in lane.held && order.takenAt(f.at, f.seq) !in index..at
            else -> false
        }
    }

    /** As the other, of a caller whose place the replay has given out already. */
    private fun leftInTime(
        index: Int,
        f: Leaving,
    ): Boolean {
        val lane = lanes[f.at.name] ?: return false
        return f.seq in lane.places && leftInTime(index, lane, f)
    }

    /** The turn or the pass that follows takes [places]: they are submitted now, in its order, and what was given up is given up. */
    private fun take(
        lane: Lane,
        places: TakenPlaces,
    ) {
        for (i in 0 until places.size) {
            val seq = places.place(i)
            val place = lane.places[seq.raw] ?: continue
            if (places.fate(i) == Fate.PassedOver) place.to = PassedOver(lane.session, seq)
            if (lane.held.remove(seq.raw)) {
                val _ = lane.session.submit(seq)
            }
            if (places.fate(i) == Fate.GivenUp && lane.cancelled.add(seq.raw)) {
                val _ = lane.session.cancelQueued(seq)
            }
            if (lane.leavers.remove(seq.raw)) {
                val _ = lane.session.abandon(seq)
            }
        }
    }

    /** The recorded session dialled before its plan's time, which a hint of its network does (it is back, or another): so does this one. */
    private fun dialIfWaiting(lane: Lane) {
        if (lane.links.held == Held.Nothing && lane.transport.waiting == 0) lane.transport.dialNow()
    }

    /** The recorded dial was over with [f]'s end: the new code's is too, because its link ended, or because it left the link itself. */
    private fun dialAnswered(
        index: Int,
        lane: Lane,
        f: DialAnswered,
    ) {
        val left = lane.over.removeFirstOrNull()
        when (val held = lane.links.held) {
            is Held.By -> {
                val link = held.link
                if (left == null && link.ended == null) {
                    if (!player.wraps(lane.session) && goesOn(index, f.at, held.number)) {
                        return stuck(
                            index,
                            "the recording leaves link ${held.number} while it is up; ${player.nameOf(f.at)} has no transport of its own " +
                                "that does (MachineFactory.transport)",
                        )
                    }
                    // A dial is over when its link is: the new code's link is still up, so the dial is not answered.
                    return refuse(index, "dial answered with ${f.end}", "the link is still up")
                }
                if (left != null && "$left" != "${f.end}") differ(index, "dial answered with ${f.end}", "dial answered with $left")
                lane.links.leave()
                val end = link.ended
                if (end != null) {
                    // A protocol's own transport hears how its link ended, and may go on to another that was never made: that is this answer.
                    link.answer(if (player.wraps(lane.session)) end else f.end)
                    if (lane.over.isEmpty() && lane.transport.waiting > 0) lane.transport.refuse(f.end)
                }
            }
            Held.Nothing -> {
                dialIfWaiting(lane)
                if (lane.transport.waiting == 0) return refuse(index, "dial answered ${f.end}", "no dial is waiting")
                lane.transport.refuse(f.end)
            }
        }
        // The answer given here reached the session at once: it is this fact's, not a later one's.
        if (left == null) lane.over.clear()
    }

    /** Whether the recording still has something of link [link] of the session [at] after [index]. */
    private fun goesOn(
        index: Int,
        at: Where.Session,
        link: LinkNumber,
    ): Boolean =
        (index + 1 until facts.size).any {
            val f = facts[it].fact as ReplayFact
            f.at == at && f is LinkFact && f !is Released && f !is ReplayAnswer && f.link == link
        }

    /** Counts [seq]'s next step reached in the recording's order, and answers how many were reached before it. */
    private fun reached(
        lane: Lane,
        seq: Long,
    ): Int {
        val before = lane.reached[seq] ?: 0
        lane.reached[seq] = before + 1
        return before
    }

    /** The steps the recording holds of the upload of the call at [seq] in [at], in order: its pieces, then its end. */
    private fun stepsOf(
        at: Where.Session,
        seq: Long,
    ): List<ReplayFact> =
        facts
            .map { it.fact }
            .filter {
                (it is UploadSent && it.at == at && it.seq == seq) ||
                    (it is UploadEnded && it.at == at && it.seq == seq)
            }.map { it as ReplayFact }

    /** An owned piece of [size] zero bytes: the stand-in for a piece the recording never saw taken. */
    @OptIn(InternalBufferApi::class)
    private fun blankPiece(size: Int): com.ditchoom.buffer.pool.ByteSegments {
        val chunk = memory.allocate(maxOf(size, 1).bytes)
        repeat(size) { chunk.writeByte(0) }
        chunk.resetForRead()
        return byteSegmentsOfChunk(chunk)
    }

    /** An owned copy of the piece [f] kept: the replayed call offers it to its connection, which closes it. */
    @OptIn(InternalBufferApi::class)
    private fun copyOfPiece(f: UploadSent): com.ditchoom.buffer.pool.ByteSegments {
        val chunk = memory.allocate(f.size.bytes)
        f.writeTo(chunk)
        chunk.resetForRead()
        return byteSegmentsOfChunk(chunk)
    }

    @OptIn(InternalBufferApi::class)
    private fun arrive(
        index: Int,
        f: Arrived,
    ) {
        val lane = lane(f.at, facts[index].at)
        clock.advanceTo(f.now)
        val link = lane.links.up(f.link) ?: return refuse(index, "${f.size} B arrived", "no link is open")
        if (link.leftover != f.kept) differ(index, "the machine left ${f.kept} B unread", "the machine left ${link.leftover} B unread")
        val fresh = memory.allocate(maxOf(f.size, 1).bytes)
        try {
            f.writeTo(fresh)
            fresh.resetForRead()
            val _ = link.offer(fresh, f.mark, f.now)
        } finally {
            fresh.freeNativeMemory()
        }
    }

    /**
     * A turn of output: its room and the answers to the bodies it linked come from the facts inside it. Another link's facts may
     * stand among them (two links, two threads): they are played in their own place.
     */
    private fun flush(
        i: Int,
        began: FlushBegan,
    ) {
        val lane = lane(began.at, facts[i].at)
        var room = 0
        // Bodies the machine linked before it first asked for the buffer: the room recorded is what was left after them.
        var linkedFirst = 0L
        var asked = false
        // Whether the lane had stopped reading in this turn: the outlet says it, as it did when this was recorded.
        var starved = false
        val puts = ArrayList<Boolean>()
        val given = ArrayList<Int>()
        // What the app did while the turn was under way is done before it: the turn may have run it. Only the turn of the link the
        // session is on can have; a link the session has left runs nothing of it.
        var runsCalls = lane.links.isHeld(began.link)
        val end = turnEnd(i, began)
        val taken = (i + 1 until end).firstOrNull { j -> facts[j].fact.let { it is CallsTaken && it.isOf(began) } }
        val places =
            if (taken ==
                null
            ) {
                emptySet()
            } else {
                (facts[taken].fact as CallsTaken).places.let { all -> (0 until all.size).mapTo(HashSet()) { all.place(it).raw } }
            }
        val takes = if (saysTaken) (i + 1 until end).sumOf { taken(it, began) } else Int.MAX_VALUE
        // The calls placed once the turn had taken what it took: they are a later turn's.
        val placedLate = HashSet<Long>()
        for (j in i + 1 until end) {
            val g = facts[j].fact as ReplayFact
            if (g.at != began.at) continue
            when {
                g is RoomGiven && g.isOf(began) -> {
                    room = g.room
                    asked = true
                    given += j
                }
                g is ReadsStarved && g.isOf(began) -> {
                    starved = true
                    given += j
                }
                g is LinkAnswered && g.isOf(began) -> {
                    puts += g.answer == Put.Taken
                    if (!asked && g.answer == Put.Taken) linkedFirst += g.size
                    given += j
                }
                g is DialAnswered || g is LinkOpened -> runsCalls = false
                g is CallsTaken && g.isOf(began) -> given += j
                g is CloseSeen && g.isOf(began) -> {
                    playEarly(j)
                }
                runsCalls && (g is Reserved || g is Submitted) && (if (saysOrder) g.place() !in places else lane.inbox >= takes) ->
                    placedLate += g.place()
                // The lane was first: what it did in this turn made it too late.
                saysOrder && g is Abandoned && g.settle.isGone -> Unit
                runsCalls && g.place() in placedLate -> Unit
                g is Released && g.isOf(began) || runsCalls && (g.isTheApps() || g is LayerEvent) -> {
                    playEarly(j)
                }
            }
        }
        if (saysOrder && taken != null) take(lane, (facts[taken].fact as CallsTaken).places)
        step(i) {
            clock.advanceTo(began.now)
            val link = lane.links.up(began.link) ?: return@step refuse(i, "a turn to write", "no link is open")
            val next = link.flush((room + linkedFirst).coerceIn(0L, MAX_ROOM.toLong()).toInt(), puts, began.now, starved)
            if (saysTaken) lane.inbox -= takes
            // A pump ends the link of a machine that aborts, telling it so.
            next.fold({ }, { }, { }) { code -> if (link.ended == null) link.end(End.WeReset(code), began.now) }
        }
        // The room and the answers to linked bodies are inputs of the turn: delivered with it.
        for (k in given) {
            deliveredInputs.add(numbered[k])
            playedEarly[k] = true
        }
    }

    /** How many operations the fact at [index] says that the turn [began] took. */
    private fun taken(
        index: Int,
        began: FlushBegan,
    ): Int {
        val f = facts[index].fact as ReplayFact
        return if (f is CallsTaken && f.isOf(began)) f.count else 0
    }

    /** Where the turn that began at [i] is over: at its end, or where its link goes on without one (a machine that threw). */
    private fun turnEnd(
        i: Int,
        began: FlushBegan,
    ): Int {
        for (j in i + 1 until facts.size) {
            val f = facts[j].fact as ReplayFact
            if ((f is FlushEnded || f is FlushBegan || f is Arrived || f is LinkEnded) && f.isOf(began)) return j
        }
        return facts.size
    }

    // ── what differs ─────────────────────────────────────────────────────────────────────────────────────────────────

    private fun refuse(
        index: Int,
        recorded: String,
        played: String,
    ) {
        refused = true
        differ(index, recorded, played)
    }

    private fun stuck(
        index: Int,
        why: String,
    ) {
        refused = true
        differ(index, "", why, kind = Kind.Stuck)
    }

    private fun differ(
        index: Int,
        recorded: String,
        played: String,
        kind: Kind = Kind.Differs,
    ) {
        val r = facts[index]
        val f = r.fact as ReplayFact
        differences += Difference(index, r.at, numbered[index], describe(f), f.at, recorded, played, kind)
    }

    /**
     * The answers the machines gave, in order, against the recording's: those of each link by themselves, for two links that are open
     * at once answer in no order of their own, and those of the session.
     */
    private fun compareAnswers() {
        val played =
            replayed
                .recording()
                .all
                .map { it.fact }
                .filterIsInstance<ReplayFact>()
                .groupBy { it.at.name }
        for (lane in lanes.values) {
            val now = played[lane.played].orEmpty().groupBy { source(it) }
            val was = lane.answers.groupBy { (_, answer) -> lane.links.asPlayed(answer) }
            for (source in was.keys + now.keys) compareAnswers(lane, source, was[source].orEmpty(), now[source].orEmpty())
        }
    }

    private fun compareAnswers(
        lane: Lane,
        source: Source,
        was: List<Pair<Int, ReplayAnswer>>,
        played: List<ReplayFact>,
    ) {
        val now = played.filterIsInstance<ReplayAnswer>()
        for (k in 0 until maxOf(now.size, was.size)) {
            val recordedAnswer = was.getOrNull(k)?.second
            val playedAnswer = now.getOrNull(k)
            val recordedText = recordedAnswer?.let { answerText(it, playedAnswer ?: it, recorded = true) }
            val playedText = playedAnswer?.let { answerText(it, recordedAnswer ?: it, recorded = false) }
            if (recordedText == playedText) continue
            if (recordedAnswer == null && isCutAway(lane, source, k, played)) return
            val at = was.getOrNull(k)?.first
            // An answer the recording has not: it belongs after the last input of what gave it.
            val last = lastInputOf(lane, source)
            val input = inputBefore(at ?: last, lane, source)
            differences +=
                Difference(
                    at ?: (last + 1),
                    facts[input].at,
                    numbered[input],
                    describe(facts[input].fact as ReplayFact),
                    lane.at,
                    recordedText ?: "no further answer",
                    playedText ?: "no answer",
                    Kind.Differs,
                )
            return
        }
    }

    /**
     * Whether the recording was cut while [source] was still answering its last input, and its [k]th answer in the replay is one to that input:
     * the recording could not hold it. An answer to an earlier input is not, nor is any once the recording has the end of the last answer.
     */
    private fun isCutAway(
        lane: Lane,
        source: Source,
        k: Int,
        played: List<ReplayFact>,
    ): Boolean {
        if (recording.handed !is Handed.CutAt) return false
        val wasAnswering =
            facts
                .map { it.fact as ReplayFact }
                .lastOrNull { (it.isAnswered() || it.endsAnAnswer()) && it.at == lane.at && lane.links.asPlayed(it) == source }
                ?.isAnswered() ?: false
        if (!wasAnswering) return false
        val last = played.indexOfLast { it.isAnswered() }
        return last >= 0 && k >= played.subList(0, last).count { it is ReplayAnswer }
    }

    /** Whether a machine, or the session, answers this with facts of its own. */
    private fun ReplayFact.isAnswered(): Boolean = this is Arrived || this is FlushBegan || this is OfflinePassBegan

    /** Whether nothing more of an answer follows this: its last fact, or the end of the link (a machine that threw gave none). */
    private fun ReplayFact.endsAnAnswer(): Boolean = this is Wanted || this is FlushEnded || this is OfflinePassEnded || this is LinkEnded

    /** The index of the last input of [lane] in the recording that [source] can have answered. */
    private fun lastInputOf(
        lane: Lane,
        source: Source,
    ): Int = facts.indices.lastOrNull { (facts[it].fact as ReplayFact).let { f -> f is ReplayInput && f.concerns(lane, source) } } ?: 0

    /** The lane input that an answer of [source] at [index] answers: the nearest before it. */
    private fun inputBefore(
        index: Int,
        lane: Lane,
        source: Source,
    ): Int {
        var j = minOf(index, facts.size - 1)
        while (j > 0) {
            val f = facts[j].fact as ReplayFact
            if ((f is Arrived || f is FlushBegan || f is OfflinePassBegan) && f.concerns(lane, source)) return j
            j--
        }
        return j
    }

    /** Whether this recorded fact is [lane]'s, and of no other link than [source]'s. */
    private fun ReplayFact.concerns(
        lane: Lane,
        source: Source,
    ): Boolean = at == lane.at && (source == Source.Session || this !is LinkFact || lane.links.asPlayed(this) == source)

    /** At the end of a whole recording, a session still waiting for a dial the recording never answered: the peer is a tape. */
    private fun waitingDials() {
        if (recording.handed != Handed.Whole) return
        for (lane in lanes.values) {
            if (lane.transport.waiting > 0 && lane.links.held == Held.Nothing) {
                val at = facts.lastOrNull()?.at ?: Nanos(0)
                differences +=
                    Difference(
                        facts.size,
                        at,
                        numbered.lastOrNull() ?: 0,
                        "the end of the recording",
                        lane.at,
                        "no dial after this",
                        "the session dialled again; the recording has no answer for it",
                        Kind.Stuck,
                    )
            }
        }
    }

    private fun result(): ReplayResult {
        val first = differences.minByOrNull { it.order } ?: return ReplayResult.Same
        if (first.kind == Kind.Stuck) return ReplayResult.Stuck(first.at, "${first.session}: ${first.played}", recording.lacks)
        return ReplayResult.Different(
            first.at,
            first.input,
            first.what,
            first.session,
            first.recorded,
            first.played,
            deliveredInputs.count { it > first.input },
            misfitInputs.count { it > first.input },
            recording.lacks,
        )
    }

    /** What [a] says, for comparing with [other], the answer at its place in the other run: bytes that were kept say where they first differ. */
    private fun answerText(
        a: ReplayAnswer,
        other: ReplayAnswer,
        recorded: Boolean,
    ): String =
        when (a) {
            is BytesSent -> if (other is BytesSent) sentText(a, other, recorded) else "sent ${a.size} B"
            is Wanted -> "wanted ${a.want}"
            is OfflinePassEnded -> "an offline pass settled ${a.settled}"
            is FlushEnded -> "wrote ${a.wrote} B (hash ${a.hash.toULong().toString(16)}), ${a.cuts} cuts, ${a.links} links, then ${a.next}"
        }

    /** [a] as sent bytes, and where it first differs from [other]: the first different byte, or the end of the shorter. */
    private fun sentText(
        a: BytesSent,
        other: BytesSent,
        recorded: Boolean,
    ): String {
        val mine = memory.allocate(maxOf(a.size, 1).bytes)
        val theirs = memory.allocate(maxOf(other.size, 1).bytes)
        try {
            a.writeTo(mine)
            other.writeTo(theirs)
            val common = minOf(a.size, other.size)
            var at = 0
            while (at < common && mine[at] == theirs[at]) at++
            if (at == a.size && at == other.size) return "sent ${a.size} B"
            val what =
                when {
                    at == a.size -> "ends there"
                    else -> "byte 0x${(mine[at].toInt() and 0xff).toString(16).padStart(2, '0')}"
                }
            return "sent ${a.size} B, ${if (recorded) "recorded" else "played"} $what at byte $at"
        } finally {
            mine.freeNativeMemory()
            theirs.freeNativeMemory()
        }
    }

    private fun describe(f: ReplayFact): String =
        when (f) {
            is Arrived -> "${f.size} B from the peer"
            is FlushBegan -> "a turn to write"
            is LinkOpened -> "link opened"
            is LinkEnded -> "link ended with ${f.end}"
            is DialAnswered -> "dial answered with ${f.end}"
            else -> f.toString().substringAfter(' ').substringAfter(' ')
        }
}

/** Stands for an operation whose recorded one ran and asked nothing of the machine. */
private class PassedOver(
    private val session: Session,
    private val seq: Seq,
) : Op() {
    override fun run(now: Nanos) {
        val _ = session.settle(seq, OpResult(0))
    }

    override fun settled(outcome: OpResult) = Unit

    override fun ended(end: Failure) = Unit

    override fun save(into: CallBuilder) = Unit
}

/** An operation placed before its call is known: forwards to what the recording's call became. */
private class Forwarding : Op() {
    var to: Op = Nothing

    override fun run(now: Nanos) = to.run(now)

    override fun settled(outcome: OpResult) = to.settled(outcome)

    override fun ended(end: Failure) = to.ended(end)

    override fun reached(milestone: OpResult) = to.reached(milestone)

    override fun offline(now: Nanos): Due = to.offline(now)

    override fun stored(
        how: Settlement,
        now: Nanos,
    ) = to.stored(how, now)

    override fun cancelled(now: Nanos) = to.cancelled(now)

    override fun released() = to.released()

    override fun save(into: CallBuilder) = to.save(into)

    private object Nothing : Op() {
        override fun run(now: Nanos) = Unit

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: Failure) = Unit

        override fun save(into: CallBuilder) = Unit
    }
}
