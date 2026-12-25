package com.ditchoom.sansio

/** The kinds of fact a file's body holds: the number is the file's, and never changes for the kind it names. */
internal object FactKind {
    const val LINK_OPENED = 1
    const val ARRIVED = 2
    const val FLUSH_BEGAN = 3
    const val ROOM_GIVEN = 4
    const val LINK_ANSWERED = 5
    const val LINK_ENDED = 6
    const val DIAL_ANSWERED = 7
    const val RESERVED = 8
    const val SUBMITTED = 9
    const val ABANDONED = 10
    const val CLOSE_ASKED = 11
    const val RELEASED = 12
    const val WANTED = 13
    const val FLUSH_ENDED = 14
    const val UPLOAD_SENT = 15
    const val UPLOAD_ENDED = 16
    const val MESSAGE_HANDLED = 17
    const val RANDOM_USED = 18
    const val BYTES_SENT = 19
    const val UPLOAD_REFUSED = 20
    const val LAYER_EVENT = 21

    // Since v6.
    const val QUEUED_CANCELLED = 22
    const val STORE_ANSWERED = 23
    const val OFFLINE_BEGAN = 24
    const val OFFLINE_ENDED = 25
    const val CALLS_TAKEN = 26

    // Since v8.
    const val REDIAL_DECIDED = 27

    // Since v9.
    const val CLOSE_SEEN = 28
    const val LEAVING = 29

    // Since v10.
    const val READS_STARVED = 30

    /** The newest kind a file of format [version] can hold. */
    fun newestIn(version: Int): Int =
        when {
            version < 6 -> LAYER_EVENT
            version < 8 -> CALLS_TAKEN
            version < 9 -> REDIAL_DECIDED
            version < 10 -> LEAVING
            else -> READS_STARVED
        }
}

/** The cases of a [ReconnectDecision]. */
internal object DecisionCase {
    const val GIVE_UP = 0
    const val RETRY_AT = 1
}

/** The cases of a [QueuedCancel]. */
internal object CancelCase {
    const val CANCELLED = 0
    const val LANE_WAS_FASTER = 1
}

/** The cases of a [Want]. */
internal object WantCase {
    const val MORE = 0
    const val AT_LEAST = 1
    const val HOLD = 2
    const val STOP = 3
}

/** The cases of a [Next]. */
internal object NextCase {
    const val IDLE = 0
    const val WAKE_AT = 1
    const val REOFFER = 2
    const val ABORT = 3
}

/**
 * The facts of a recording as a file's body: each is the time since the fact before it (the first counts from [base], so the
 * clock the recorder read is not in the file), its kind, its session (a number: the first time a session is named its name
 * follows), its link when it is about one ([LinkFact]), and the fields of its kind, as [RecordingReader] reads them back. A clock reading a fact holds (`now`) is the
 * difference to the fact's own time.
 */
internal class Body(
    private val sink: FileSink,
    private val base: Long,
) {
    private val sessions = HashMap<String, Int>()
    private var previous = base
    private var stamp = base

    /** A reading of the transport's clock ([Nanos] of zero: none was read) as its difference to the fact's own time. */
    private fun moment(now: Nanos) {
        if (now.raw == 0L) {
            sink.varint(0)
            return
        }
        sink.varint(zigzag(now.raw - stamp) + 1)
    }

    fun facts(list: List<Recorded<Observed>>) {
        for (r in list) fact(r)
    }

    private fun fact(r: Recorded<Observed>) {
        val f = r.fact as ReplayFact
        stamp = r.at.raw
        sink.varint(zigzag(stamp - previous))
        previous = stamp
        sink.byte(kindOf(f))
        session(f.at)
        if (f is LinkFact) sink.varint(f.link.raw.toLong())
        when (f) {
            is LinkOpened -> {
                moment(f.now)
                sink.text(f.rung.text)
            }
            is Arrived -> {
                moment(f.now)
                sink.varint(f.mark.raw.toLong())
                sink.varint(f.kept.toLong())
                sink.varint(f.size.toLong())
                sink.content(f.size) { f.writeTo(it) }
            }
            is FlushBegan -> moment(f.now)
            is RoomGiven -> sink.varint(f.room.toLong())
            is ReadsStarved -> Unit
            is CallsTaken -> {
                sink.varint(f.count.toLong())
                places(f.places)
            }
            is CloseSeen -> {
                sink.varint(f.within.inWholeNanoseconds)
                sink.endCode(f.code)
            }
            is Leaving -> sink.varint(f.seq)
            is LinkAnswered -> {
                sink.varint(f.size)
                sink.byte(f.answer.raw)
            }
            is LinkEnded -> {
                moment(f.now)
                FailureCodec.write(sink, f.end)
            }
            is DialAnswered -> {
                moment(f.now)
                FailureCodec.write(sink, f.end)
            }
            is RedialDecided ->
                f.decision.fold({ sink.byte(DecisionCase.GIVE_UP) }) {
                    sink.byte(DecisionCase.RETRY_AT)
                    moment(it)
                }
            is Reserved -> sink.varint(f.seq)
            is Submitted -> submitted(f)
            is Abandoned -> {
                sink.varint(f.seq)
                sink.byte(f.settle.raw)
            }
            is QueuedCancelled -> {
                sink.varint(f.seq)
                sink.byte(
                    when (f.cancel) {
                        QueuedCancel.Cancelled -> CancelCase.CANCELLED
                        QueuedCancel.LaneWasFaster -> CancelCase.LANE_WAS_FASTER
                    },
                )
            }
            is StoreAnswered -> {
                sink.varint(f.place)
                sink.byte(f.how.raw)
            }
            is OfflinePassBegan -> {
                moment(f.now)
                sink.varint(f.taking.toLong())
                places(f.places)
            }
            is OfflinePassEnded -> sink.varint(f.settled.toLong())
            is CloseAsked -> {
                sink.varint(f.within.inWholeNanoseconds)
                sink.endCode(f.code)
            }
            is Released -> {
                sink.varint(f.credit.toLong())
                sink.varint(f.bytes)
            }
            is UploadSent -> {
                sink.varint(f.seq)
                sink.varint(f.size.toLong())
                sink.content(f.size) { f.writeTo(it) }
            }
            is UploadEnded -> {
                sink.varint(f.seq)
                trailers(f.trailers)
            }
            is UploadRefused -> {
                sink.varint(f.seq)
                sink.varint(f.step.toLong())
                sink.varint((f.size + 1).toLong())
            }
            is MessageHandled -> {
                sink.varint(f.ring.toLong())
                sink.varint(f.seq)
                sink.byte(f.how.raw)
            }
            is RandomUsed -> {
                sink.varint(f.size.toLong())
                sink.content(f.size) { f.writeTo(it) }
            }
            is BytesSent -> {
                sink.varint(f.size.toLong())
                sink.content(f.size) { f.writeTo(it) }
            }
            is LayerEvent -> call(f.call)
            is Wanted -> want(f.want)
            is FlushEnded -> {
                sink.varint(f.wrote.toLong())
                sink.varint(f.cuts.toLong())
                sink.varint(f.links.toLong())
                sink.fixed64(f.hash)
                next(f.next)
            }
        }
    }

    private fun places(taken: TakenPlaces) {
        sink.varint(taken.size.toLong())
        for (i in 0 until taken.size) sink.varint(taken.word(i))
    }

    private fun session(at: Where.Session) {
        val known = sessions[at.name]
        if (known != null) {
            sink.varint(known.toLong())
            return
        }
        sink.varint(sessions.size.toLong())
        sessions[at.name] = sessions.size
        sink.text(at.name)
    }

    private fun submitted(f: Submitted) {
        sink.varint(f.seq)
        call(f.call)
    }

    private fun call(call: CallParts) {
        sink.text(call.kind)
        sink.varint(call.numberCount.toLong())
        for (i in 0 until call.numberCount) sink.varint(call.number(i))
        sink.varint(call.partCount.toLong())
        for (i in 0 until call.partCount) {
            val size = call.partSize(i)
            sink.varint(size.toLong())
            sink.content(size) { call.writePartTo(i, it) }
        }
    }

    private fun trailers(fields: Fields) {
        sink.varint(fields.size.toLong())
        for (i in 0 until fields.size) {
            sink.text(fields.name(i).text)
            val value = fields.value(i)
            val size = value.remaining()
            sink.varint(size.toLong())
            sink.content(size) { it.write(value, value.position(), size) }
        }
    }

    private fun want(want: Want) {
        want.fold({ sink.byte(WantCase.MORE) }, {
            sink.byte(WantCase.AT_LEAST)
            sink.varint(it.inWholeBytes)
        }, { sink.byte(WantCase.HOLD) }, {
            sink.byte(WantCase.STOP)
            sink.endCode(it)
        })
    }

    private fun next(next: Next) {
        next.fold({ sink.byte(NextCase.IDLE) }, {
            sink.byte(NextCase.WAKE_AT)
            moment(it)
        }, { sink.byte(NextCase.REOFFER) }, {
            sink.byte(NextCase.ABORT)
            sink.endCode(it)
        })
    }

    private fun kindOf(f: ReplayFact): Int =
        when (f) {
            is LinkOpened -> FactKind.LINK_OPENED
            is Arrived -> FactKind.ARRIVED
            is FlushBegan -> FactKind.FLUSH_BEGAN
            is RoomGiven -> FactKind.ROOM_GIVEN
            is ReadsStarved -> FactKind.READS_STARVED
            is CallsTaken -> FactKind.CALLS_TAKEN
            is CloseSeen -> FactKind.CLOSE_SEEN
            is Leaving -> FactKind.LEAVING
            is LinkAnswered -> FactKind.LINK_ANSWERED
            is LinkEnded -> FactKind.LINK_ENDED
            is DialAnswered -> FactKind.DIAL_ANSWERED
            is RedialDecided -> FactKind.REDIAL_DECIDED
            is Reserved -> FactKind.RESERVED
            is Submitted -> FactKind.SUBMITTED
            is Abandoned -> FactKind.ABANDONED
            is QueuedCancelled -> FactKind.QUEUED_CANCELLED
            is StoreAnswered -> FactKind.STORE_ANSWERED
            is OfflinePassBegan -> FactKind.OFFLINE_BEGAN
            is OfflinePassEnded -> FactKind.OFFLINE_ENDED
            is CloseAsked -> FactKind.CLOSE_ASKED
            is Released -> FactKind.RELEASED
            is Wanted -> FactKind.WANTED
            is FlushEnded -> FactKind.FLUSH_ENDED
            is UploadSent -> FactKind.UPLOAD_SENT
            is UploadEnded -> FactKind.UPLOAD_ENDED
            is UploadRefused -> FactKind.UPLOAD_REFUSED
            is MessageHandled -> FactKind.MESSAGE_HANDLED
            is RandomUsed -> FactKind.RANDOM_USED
            is BytesSent -> FactKind.BYTES_SENT
            is LayerEvent -> FactKind.LAYER_EVENT
        }
}

/** A signed number as an unsigned one that is small when the number is: 0, -1, 1, -2 are 0, 1, 2, 3. */
internal fun zigzag(v: Long): Long = (v shl 1) xor (v shr 63)

internal fun unzigzag(v: Long): Long = (v ushr 1) xor -(v and 1)
