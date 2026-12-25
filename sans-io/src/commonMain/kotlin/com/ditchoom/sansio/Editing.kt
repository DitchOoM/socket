@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.writeText

/** Makes a [Recording] that an edit asked for, from the replay facts of [source]. */
internal class Editing(
    private val source: Recording<out Replayable>,
    private val memory: BufferFactory,
) {
    private val facts: List<Recorded<Observed>> = source.all.filter { it.fact is ReplayFact }

    fun apply(edit: RecordingEdit): Edited =
        when (edit) {
            is RecordingEdit.KeepFirst -> keepFirst(edit.facts)
            is RecordingEdit.DropSession -> view(facts.filter { (it.fact as ReplayFact).at != edit.session }, source.handed)
            is RecordingEdit.DropCall -> dropCall(edit)
            is RecordingEdit.ShortenGap -> shortenGap(edit)
            is RecordingEdit.JoinArrivals -> joinArrivals(edit.first)
            is RecordingEdit.DropArrival -> dropArrival(edit.index)
            is RecordingEdit.DropTurn -> dropTurn(edit.index)
            is RecordingEdit.Scrub -> Scrubbing(memory, edit.secrets, edit.contents).run(facts, source.handed, this)
            is RecordingEdit.AnsweredBy -> answeredBy(edit.replayed, edit.named)
        }

    /** A copy of everything, owned by a recorder of its own. */
    fun copyAll(): Recorder<FromStart> {
        val cloner = Cloner(memory, { it }, { _, q -> q })
        try {
            return build(facts.map { it.at to cloner.clone(it.fact as ReplayFact) }, source.handed, cloner.made)
        } catch (e: Throwable) {
            cloner.releaseAll()
            throw e
        }
    }

    private fun view(
        kept: List<Recorded<Observed>>,
        handed: Handed,
    ): Edited = Edited(Recording(kept, 0, handed, source.lacks), Owner.Shared, 0.bytes)

    private fun keepFirst(count: Int): Edited {
        val n = count.coerceIn(0, facts.size)
        if (n == facts.size) return view(facts, source.handed)
        val last = if (n == 0) Nanos(0) else facts[n - 1].at
        return view(facts.subList(0, n), Handed.CutAt(last, CutWhy.CutDown))
    }

    private fun dropCall(edit: RecordingEdit.DropCall): Edited {
        val cloner = Cloner(memory, { it }, { s, q -> if (s == edit.session && q > edit.seq) q - 1 else q })
        val out = ArrayList<Pair<Nanos, ReplayFact>>(facts.size)
        try {
            for (r in facts) {
                val f = r.fact as ReplayFact
                if (f.at == edit.session && callSeq(f) == edit.seq) continue
                out += r.at to cloner.clone(if (f.at == edit.session) f.without(edit.seq) else f)
            }
            return owned(build(out, source.handed, cloner.made), 0)
        } catch (e: Throwable) {
            cloner.releaseAll()
            throw e
        }
    }

    /** This, not taking the operation at [seq], when it is what a turn or a pass took. */
    private fun ReplayFact.without(seq: Long): ReplayFact =
        when (this) {
            is CallsTaken -> CallsTaken(at, link, count, places.without(seq))
            is OfflinePassBegan -> OfflinePassBegan(at, now, taking, places.without(seq))
            else -> this
        }

    private fun dropArrival(index: Int): Edited {
        if (index !in facts.indices) return view(facts, source.handed)
        val a = facts[index].fact
        if (a !is Arrived) return view(facts, source.handed)
        var answer = -1
        for (j in index + 1 until facts.size) {
            val f = facts[j].fact as ReplayFact
            if (f.at != a.at || f is LinkFact && f.link != a.link) continue
            if (f is Wanted) answer = j
            break
        }
        return view(facts.filterIndexed { i, _ -> i != index && i != answer }, source.handed)
    }

    private fun dropTurn(index: Int): Edited {
        if (index !in facts.indices) return view(facts, source.handed)
        val begun = facts[index].fact
        if (begun !is FlushBegan) return view(facts, source.handed)
        val gone = HashSet<Int>()
        gone += index
        for (j in index + 1 until facts.size) {
            val f = facts[j].fact as ReplayFact
            if (f.at != begun.at || f !is LinkFact || f.link != begun.link) continue
            if (f is FlushBegan) break
            if (f is RoomGiven || f is ReadsStarved || f is LinkAnswered || f is BytesSent || f is CallsTaken) gone += j
            if (f is FlushEnded) {
                gone += j
                break
            }
        }
        return view(facts.filterIndexed { i, _ -> i !in gone }, source.handed)
    }

    private fun callSeq(f: ReplayFact): Long =
        when (f) {
            is Reserved -> f.seq
            is Submitted -> f.seq
            is Abandoned -> f.seq
            is QueuedCancelled -> f.seq
            is Leaving -> f.seq
            is UploadSent -> f.seq
            is UploadEnded -> f.seq
            is UploadRefused -> f.seq
            else -> -1L
        }

    private fun shortenGap(edit: RecordingEdit.ShortenGap): Edited {
        val index = edit.before.coerceIn(1, maxOf(1, facts.size - 1))
        if (facts.size < 2) return copyOwned()
        val prev = facts[index - 1].at.raw
        val gap = facts[index].at.raw - prev
        val delta = maxOf(0L, gap - edit.to.inWholeNanoseconds)
        val shift: (Nanos) -> Nanos = { t -> if (t.raw > prev) Nanos(maxOf(prev, t.raw - delta)) else t }
        val cloner = Cloner(memory, shift, { _, q -> q })
        val out = ArrayList<Pair<Nanos, ReplayFact>>(facts.size)
        try {
            for (r in facts) out += shift(r.at) to cloner.clone(r.fact as ReplayFact)
            val handed =
                when (val h = source.handed) {
                    Handed.Whole -> h
                    is Handed.CutAt -> Handed.CutAt(shift(h.time), h.why, h.lost)
                }
            return owned(build(out, handed, cloner.made), 0)
        } catch (e: Throwable) {
            cloner.releaseAll()
            throw e
        }
    }

    private fun copyOwned(): Edited = owned(copyAll(), 0)

    private fun joinArrivals(first: Int): Edited {
        if (first !in facts.indices) return copyOwned()
        val a = facts[first].fact
        if (a !is Arrived) return copyOwned()
        var second = -1
        for (j in first + 1 until facts.size) {
            val f = facts[j].fact as ReplayFact
            if (f.at != a.at) continue
            if (f is Arrived && f.link == a.link) second = j
            break
        }
        if (second < 0) return copyOwned()
        val b = facts[second].fact as Arrived
        val cloner = Cloner(memory, { it }, { _, q -> q })
        val out = ArrayList<Pair<Nanos, ReplayFact>>(facts.size)
        try {
            for ((i, r) in facts.withIndex()) {
                when (i) {
                    first -> {
                        val size = a.size + b.size
                        val buffer = memory.allocate(maxOf(size, 1).bytes)
                        a.writeTo(buffer)
                        b.writeTo(buffer)
                        buffer.resetForRead()
                        val joined = Arrived(a.at, a.link, a.now, b.mark, a.kept, byteSegmentsOfChunk(buffer), size)
                        cloner.made += joined
                        out += r.at to joined
                    }
                    second -> Unit
                    else -> out += r.at to cloner.clone(r.fact as ReplayFact)
                }
            }
            return owned(build(out, source.handed, cloner.made), 0)
        } catch (e: Throwable) {
            cloner.releaseAll()
            throw e
        }
    }

    private fun answeredBy(
        replayed: Recording<out Replayable>,
        named: (Where.Session) -> Where.Session,
    ): Edited {
        // A place has the number the recording gave it, in a replay too.
        val calls = HashMap<Pair<String, Long>, CallParts>()
        for (r in facts) {
            val f = r.fact
            if (f is Submitted) calls[f.at.name to f.seq] = f.call
        }
        val cloner = Cloner(memory, { it }, { _, q -> q }, named)
        val out = ArrayList<Pair<Nanos, ReplayFact>>()
        try {
            for (r in replayed.all) {
                val f = r.fact
                if (f !is ReplayFact) continue
                if (f is Submitted) {
                    out += r.at to cloner.clone(Submitted(f.at, f.seq, calls[named(f.at).name to f.seq] ?: f.call))
                } else {
                    out += r.at to cloner.clone(f)
                }
            }
            return owned(build(out, source.handed, cloner.made, replayed.lacks), 0)
        } catch (e: Throwable) {
            cloner.releaseAll()
            throw e
        }
    }

    private fun owned(
        recorder: Recorder<FromStart>,
        overwritten: Long,
    ): Edited = Edited(recorder.recording(), Owner.Owns(recorder), overwritten.bytes)

    /** The recorder that holds [out]: its budget is what the facts and their copies cost, whole entries. */
    fun build(
        out: List<Pair<Nanos, ReplayFact>>,
        handed: Handed,
        made: MutableList<HoldsBytes>,
        lacks: Lacks = source.lacks,
    ): Recorder<FromStart> {
        var held = 0L
        for ((_, f) in out) if (f is HoldsBytes) held += f.held.inWholeBytes
        val budget = out.size.toLong() * Recorder.ENTRY_BYTES + held
        val recorder =
            Recorder.readBack(
                ((budget + Recorder.ENTRY_BYTES - 1) / Recorder.ENTRY_BYTES * Recorder.ENTRY_BYTES).bytes,
                handed,
                lacks,
            )
        for ((at, f) in out) recorder.add(at, f)
        if (recorder.recording().all.size != out.size || recorder.used.inWholeBytes != budget) {
            val kept = recorder.recording().all.size
            recorder.release()
            throw RecordingMiscounted(kept, out.size)
        }
        if (handed is Handed.CutAt) recorder.cut(handed.time)
        made.clear()
        return recorder
    }

    /** What an edit made that owns its facts: [Edited] with the recorder that keeps them. */
    fun built(
        recorder: Recorder<FromStart>,
        overwritten: Long,
        findings: ScrubFindings,
    ): Edited = Edited(recorder.recording(), Owner.Owns(recorder), overwritten.bytes, findings)
}

/** Makes copies of facts, with the times and places of calls moved as asked: every copy of bytes is the cloner's, in [made] until a recorder takes it. */
internal class Cloner(
    private val memory: BufferFactory,
    private val time: (Nanos) -> Nanos,
    private val seq: (Where.Session, Long) -> Long,
    private val place: (Where.Session) -> Where.Session = { it },
) {
    val made = ArrayList<HoldsBytes>()

    fun releaseAll() {
        for (m in made) m.release()
        made.clear()
    }

    fun clone(f: ReplayFact): ReplayFact {
        val at = place(f.at)
        return when (f) {
            is LinkOpened -> LinkOpened(at, f.link, time(f.now), f.rung)
            is Arrived -> arrived(f).first
            is FlushBegan -> FlushBegan(at, f.link, time(f.now))
            is LinkEnded -> LinkEnded(at, f.link, time(f.now), f.end)
            is DialAnswered -> DialAnswered(at, time(f.now), f.end)
            is Reserved -> Reserved(at, seq(f.at, f.seq))
            is Submitted -> submitted(f).first
            is Abandoned -> Abandoned(at, seq(f.at, f.seq), f.settle)
            is QueuedCancelled -> QueuedCancelled(at, seq(f.at, f.seq), f.cancel)
            is StoreAnswered -> StoreAnswered(at, f.place, f.how)
            is OfflinePassBegan -> OfflinePassBegan(at, time(f.now), f.taking, places(f.at, f.places))
            is OfflinePassEnded -> OfflinePassEnded(at, f.settled)
            is FlushEnded ->
                FlushEnded(
                    at,
                    f.link,
                    f.wrote,
                    f.cuts,
                    f.links,
                    f.hash,
                    f.next.fold({ f.next }, { Next.wakeAt(time(it)) }, { f.next }, { f.next }),
                )
            is RoomGiven -> RoomGiven(at, f.link, f.room)
            is ReadsStarved -> ReadsStarved(at, f.link)
            is CallsTaken -> CallsTaken(at, f.link, f.count, places(f.at, f.places))
            is CloseSeen -> CloseSeen(at, f.link, f.within, f.code)
            is Leaving -> Leaving(at, seq(f.at, f.seq))
            is LinkAnswered -> LinkAnswered(at, f.link, f.size, f.answer)
            is RedialDecided -> RedialDecided(at, f.decision.fold({ ReconnectDecision.GiveUp }) { ReconnectDecision.retryAt(time(it)) })
            is CloseAsked -> CloseAsked(at, f.within, f.code)
            is Released -> Released(at, f.link, f.credit, f.bytes)
            is Wanted -> Wanted(at, f.link, f.want)
            is UploadSent -> uploadSent(f, at).first
            is UploadEnded -> UploadEnded(at, seq(f.at, f.seq), kept(f.kept)).also { made += it }
            is UploadRefused -> UploadRefused(at, seq(f.at, f.seq), f.step, f.size)
            is MessageHandled -> MessageHandled(at, f.ring, f.seq, f.how)
            is RandomUsed -> randomUsed(f, at).first
            is BytesSent -> bytesSent(f, at).first
            is LayerEvent -> layerEvent(f).first
        }
    }

    private fun places(
        at: Where.Session,
        of: TakenPlaces,
    ): TakenPlaces = if (of.size == 0) of else of.renumbered { seq(at, it) }

    /** A copy of the piece, and the buffer that holds its bytes. */
    fun uploadSent(
        f: UploadSent,
        at: Where.Session = place(f.at),
    ): Pair<UploadSent, PlatformBuffer> {
        val buffer = memory.room(f.size)
        f.writeTo(buffer)
        buffer.resetForRead()
        val copy = UploadSent(at, seq(f.at, f.seq), byteSegmentsOfChunk(buffer), f.size)
        made += copy
        return copy to buffer
    }

    /** A copy of the draw, and the buffer that holds its bytes. */
    fun randomUsed(
        f: RandomUsed,
        at: Where.Session = place(f.at),
    ): Pair<RandomUsed, PlatformBuffer> {
        val buffer = memory.room(f.size)
        f.writeTo(buffer)
        buffer.resetForRead()
        val copy = RandomUsed(at, byteSegmentsOfChunk(buffer), f.size)
        made += copy
        return copy to buffer
    }

    /** A copy of the bytes the machine wrote, and the buffer that holds them (none for a turn that wrote nothing). */
    fun bytesSent(
        f: BytesSent,
        at: Where.Session = place(f.at),
    ): Pair<BytesSent, List<PlatformBuffer>> {
        if (f.size == 0) return BytesSent(at, f.link, byteSegmentsOf(0L), 0).also { made += it } to emptyList()
        val buffer = memory.room(f.size)
        f.writeTo(buffer)
        buffer.resetForRead()
        val copy = BytesSent(at, f.link, byteSegmentsOfChunk(buffer), f.size)
        made += copy
        return copy to listOf(buffer)
    }

    private fun kept(from: KeptFields): KeptFields = KeptFields.copyOf(from, memory)

    /** A copy of the arrival, and the buffer that holds its new bytes (none listed for an arrival of no bytes). */
    fun arrived(f: Arrived): Pair<Arrived, List<PlatformBuffer>> {
        if (f.size ==
            0
        ) {
            return Arrived(place(f.at), f.link, time(f.now), f.mark, f.kept, byteSegmentsOf(0L), 0).also { made += it } to emptyList()
        }
        val buffer = memory.room(f.size)
        f.writeTo(buffer)
        buffer.resetForRead()
        val copy = Arrived(place(f.at), f.link, time(f.now), f.mark, f.kept, byteSegmentsOfChunk(buffer), f.size)
        made += copy
        return copy to listOf(buffer)
    }

    /** A copy of the call, and the buffers that hold its parts' new bytes, in order. */
    fun submitted(f: Submitted): Pair<Submitted, List<PlatformBuffer>> {
        val (call, buffers) = copyOf(f.call)
        val copy = Submitted(place(f.at), seq(f.at, f.seq), call)
        if (call !== CallParts.None) made += copy
        return copy to buffers
    }

    /** A copy of a layer's event, and the buffers that hold its parts' new bytes, in order. */
    fun layerEvent(f: LayerEvent): Pair<LayerEvent, List<PlatformBuffer>> {
        val (call, buffers) = copyOf(f.call)
        val copy = LayerEvent(place(f.at), call)
        made += copy
        return copy to buffers
    }

    private fun copyOf(call: CallParts): Pair<CallParts, List<PlatformBuffer>> {
        if (call === CallParts.None) return call to emptyList()
        val buffers = ArrayList<PlatformBuffer>(call.partCount)
        val parts = ArrayList<ByteSegments>(call.partCount)
        try {
            for (i in 0 until call.partCount) {
                val buffer = memory.room(maxOf(1, call.partSize(i)))
                call.writePartTo(i, buffer)
                buffer.resetForRead()
                buffers += buffer
                parts += byteSegmentsOfChunk(buffer)
            }
        } catch (e: Throwable) {
            for (p in parts) p.close()
            throw e
        }
        val numbers = List(call.numberCount) { call.number(it) }
        return CallParts(call.kind, numbers, parts) to buffers
    }
}

/** A text as bytes in a buffer of [memory]: for matching, never kept. */
internal fun BufferFactory.bytesOf(text: String): PlatformBuffer {
    val size = text.length * 3
    val buffer = allocate(maxOf(1, size).bytes)
    buffer.writeText(text)
    buffer.resetForRead()
    return buffer
}
