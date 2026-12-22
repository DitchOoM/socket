@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import kotlin.time.Duration

/**
 * What a session does to keep its inputs: the session's side of replay recording. [Off] (the default) is one reference
 * compare at each input and nothing else. A [Keeping] lane is made when the transport says it replays. What a link of the
 * session is given is kept by the [LinkLane] that [opened] makes for it. It never throws into the session.
 */
internal abstract class ReplayLane {
    /** The link numbered [link] opened: what keeps the inputs of that link. */
    abstract fun opened(
        link: LinkNumber,
        rung: RungName,
        now: Nanos,
    ): LinkLane

    /** The caller-side inputs, from any thread. */
    abstract fun reserved(seq: Long)

    abstract fun submitted(
        seq: Long,
        op: Op,
    )

    abstract fun abandoned(
        seq: Long,
        settle: Settle,
    )

    /** The caller gave up the queued place [seq], or was too late. */
    abstract fun queuedCancelled(
        seq: Long,
        cancel: QueuedCancel,
    )

    /** The store settled the append numbered [place] as [how]; any thread. */
    abstract fun stored(
        place: Long,
        how: Settlement,
    )

    /** The turn under way on [link] took [count] submitted operations, the oldest first. */
    abstract fun callsTaken(
        link: LinkNumber,
        count: Int,
    )

    /** An offline pass begins at [now], over [taking] new operations. */
    abstract fun offlineBegan(
        now: Nanos,
        taking: Int,
    )

    /** The offline pass is over: it settled [settled] operations. */
    abstract fun offlineEnded(settled: Int)

    abstract fun closeAsked(
        within: Duration,
        code: EndCode,
    )

    abstract fun dialAnswered(
        end: Failure,
        now: Nanos,
    )

    /** A copy of [piece] for [uploadSent] (or [uploadDropped]): taken before the connection is offered the piece, which it may close. */
    abstract fun uploadCopy(piece: ByteSegments): ByteSegments

    /** The connection took the piece of the call at [seq] that [copy] copies. */
    abstract fun uploadSent(
        seq: Long,
        copy: ByteSegments,
    )

    /** The connection did not take the piece [copy] copies. */
    abstract fun uploadDropped(copy: ByteSegments)

    /** The connection was offered step [step] of the call at [seq]'s content and did not take it. */
    abstract fun uploadRefused(
        seq: Long,
        step: Int,
        size: Int,
    )

    /** The connection took the end of the content of the call at [seq]. */
    abstract fun uploadEnded(
        seq: Long,
        trailers: Fields,
    )

    /** The ring numbered [ring] settled [seq] as [how]; any thread. */
    abstract fun handled(
        ring: Int,
        seq: Long,
        how: Settlement,
    )

    /** An int from [live], kept when this keeps. */
    abstract fun nextInt(live: RandomSource): Int

    /** [buffer]'s room filled by [live], kept when this keeps. */
    abstract fun fill(
        live: RandomSource,
        buffer: WriteBuffer,
    )

    object Off : ReplayLane() {
        override fun opened(
            link: LinkNumber,
            rung: RungName,
            now: Nanos,
        ): LinkLane = LinkLane.Off

        override fun reserved(seq: Long) = Unit

        override fun submitted(
            seq: Long,
            op: Op,
        ) = Unit

        override fun abandoned(
            seq: Long,
            settle: Settle,
        ) = Unit

        override fun queuedCancelled(
            seq: Long,
            cancel: QueuedCancel,
        ) = Unit

        override fun stored(
            place: Long,
            how: Settlement,
        ) = Unit

        override fun callsTaken(
            link: LinkNumber,
            count: Int,
        ) = Unit

        override fun offlineBegan(
            now: Nanos,
            taking: Int,
        ) = Unit

        override fun offlineEnded(settled: Int) = Unit

        override fun closeAsked(
            within: Duration,
            code: EndCode,
        ) = Unit

        override fun dialAnswered(
            end: Failure,
            now: Nanos,
        ) = Unit

        override fun uploadCopy(piece: ByteSegments): ByteSegments = EMPTY

        override fun uploadSent(
            seq: Long,
            copy: ByteSegments,
        ) = Unit

        override fun uploadDropped(copy: ByteSegments) = Unit

        override fun uploadRefused(
            seq: Long,
            step: Int,
            size: Int,
        ) = Unit

        override fun uploadEnded(
            seq: Long,
            trailers: Fields,
        ) = Unit

        override fun handled(
            ring: Int,
            seq: Long,
            how: Settlement,
        ) = Unit

        override fun nextInt(live: RandomSource): Int = live.nextInt()

        override fun fill(
            live: RandomSource,
            buffer: WriteBuffer,
        ) = live.fill(buffer)
    }
}

/** What a copy of no bytes is: no segments (handle 0 is never a real one, and a size of 0 never reads or closes it). */
internal val EMPTY: ByteSegments = byteSegmentsOf(0L)

/** Keeps the inputs of the session [at] in the recorder of [on]. */
internal class Keeping(
    private val on: Replaying.On,
    private val at: Where.Session,
) : ReplayLane() {
    override fun opened(
        link: LinkNumber,
        rung: RungName,
        now: Nanos,
    ): LinkLane {
        on.keep(LinkOpened(at, link, now, rung))
        return KeepingLink(on, at, link)
    }

    override fun reserved(seq: Long) = on.keep(Reserved(at, seq))

    override fun submitted(
        seq: Long,
        op: Op,
    ) {
        if (!on.recorder.admits(0)) {
            on.recorder.refuse(on.clock.now())
            return
        }
        val builder = CallBuilder(on.memory, on)
        op.save(builder)
        val call = builder.build()
        on.keep(Submitted(at, seq, call))
    }

    override fun abandoned(
        seq: Long,
        settle: Settle,
    ) = on.keep(Abandoned(at, seq, settle))

    override fun queuedCancelled(
        seq: Long,
        cancel: QueuedCancel,
    ) = on.keep(QueuedCancelled(at, seq, cancel))

    override fun stored(
        place: Long,
        how: Settlement,
    ) = on.keep(StoreAnswered(at, place, how))

    override fun callsTaken(
        link: LinkNumber,
        count: Int,
    ) = on.keep(CallsTaken(at, link, count))

    override fun offlineBegan(
        now: Nanos,
        taking: Int,
    ) = on.keep(OfflinePassBegan(at, now, taking))

    override fun offlineEnded(settled: Int) = on.keep(OfflinePassEnded(at, settled))

    override fun closeAsked(
        within: Duration,
        code: EndCode,
    ) = on.keep(CloseAsked(at, within, code))

    override fun dialAnswered(
        end: Failure,
        now: Nanos,
    ) = on.keep(DialAnswered(at, now, end))

    override fun uploadCopy(piece: ByteSegments): ByteSegments {
        val size = piece.size.inWholeBytes.toInt()
        if (size == 0) return EMPTY
        if (!on.recorder.admits(size)) {
            on.recorder.refuse(on.clock.now())
            return EMPTY
        }
        return on.copyOf(piece)
    }

    override fun uploadSent(
        seq: Long,
        copy: ByteSegments,
    ) {
        if (copy != EMPTY) on.keep(UploadSent(at, seq, copy, copy.size.inWholeBytes.toInt()))
    }

    override fun uploadDropped(copy: ByteSegments) {
        if (copy != EMPTY) copy.close()
    }

    override fun uploadRefused(
        seq: Long,
        step: Int,
        size: Int,
    ) = on.keep(UploadRefused(at, seq, step, size))

    override fun uploadEnded(
        seq: Long,
        trailers: Fields,
    ) {
        var size = 0L
        for (i in 0 until trailers.size) size += trailers.value(i).remaining()
        if (!on.recorder.admits(size.toInt())) {
            on.recorder.refuse(on.clock.now())
            return
        }
        on.keep(UploadEnded(at, seq, KeptFields.copyOf(trailers, on.memory)))
    }

    override fun handled(
        ring: Int,
        seq: Long,
        how: Settlement,
    ) = on.keep(MessageHandled(at, ring, seq, how))

    override fun nextInt(live: RandomSource): Int {
        val value = live.nextInt()
        if (!on.recorder.admits(Int.SIZE_BYTES)) {
            on.recorder.refuse(on.clock.now())
            return value
        }
        val chunk = on.memory.allocate(Int.SIZE_BYTES.bytes)
        chunk.writeInt(value)
        chunk.resetForRead()
        on.keep(RandomUsed(at, byteSegmentsOfChunk(chunk), Int.SIZE_BYTES))
        return value
    }

    override fun fill(
        live: RandomSource,
        buffer: WriteBuffer,
    ) {
        val size = buffer.remaining()
        if (size == 0) return
        if (!on.recorder.admits(size)) {
            on.recorder.refuse(on.clock.now())
            live.fill(buffer)
            return
        }
        val chunk = on.memory.allocate(size.bytes)
        live.fill(chunk)
        chunk.resetForRead()
        buffer.write(chunk, 0, size)
        on.keep(RandomUsed(at, byteSegmentsOfChunk(chunk), size))
    }
}
