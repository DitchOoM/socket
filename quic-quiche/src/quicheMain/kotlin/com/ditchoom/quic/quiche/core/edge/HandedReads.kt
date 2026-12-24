package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.stream.InHand

/** What a read has beside it in [HandedReads]: another read, or the list's end; or it is in no list. */
internal sealed interface HandedLink {
    data object Unlisted : HandedLink

    data object End : HandedLink
}

/**
 * A stream's read buffer ([hold]) as [HandedReads] lists it. Its owner makes one, with the buffer, so listing it makes no object and taking
 * it out looks at no other but its neighbours.
 */
@Confined
internal class HandedRead(
    val stream: QuicStreamId,
    private val hold: ReadHoldCell,
) : HandedLink {
    /** Whether its caller still has to take bytes it was handed. */
    fun handed(): InHand = hold.inHand()

    /** Written by [HandedReads] alone, inside the connection. */
    var before: HandedLink = HandedLink.Unlisted
        private set
    var after: HandedLink = HandedLink.Unlisted
        private set

    fun listed(
        before: HandedLink,
        after: HandedLink,
    ) {
        this.before = before
        this.after = after
    }

    fun unlisted() = listed(HandedLink.Unlisted, HandedLink.Unlisted)
}

/**
 * The reads that handed their caller bytes: until a caller takes its bytes, an end counts its stream as unread. A read leaves once its
 * stream has no reader any more ([left]). One whose block outlives that is found taken as others are listed: each [add] looks at
 * [LOOKS] of the ones before it, in turn, whatever number is listed. So this holds the reads of the live streams and of the blocks that
 * run, not the streams that came and went behind a long one. Inside the connection only.
 */
@Confined
internal class HandedReads {
    private var first: HandedLink = HandedLink.End

    /** The read the next look is at; past the last one it is the first again. */
    private var next: HandedLink = HandedLink.End

    fun add(read: HandedRead) {
        repeat(LOOKS) { look() }
        when (read.after) {
            // A stream's own reader lends one buffer again and again: it is held here once, however often it lends.
            is HandedRead, is HandedLink.End -> Unit
            is HandedLink.Unlisted -> {
                val second = first
                read.listed(HandedLink.End, second)
                if (second is HandedRead) second.listed(read, second.after)
                first = read
            }
        }
    }

    /** [read]'s stream has no reader any more: it goes, unless its caller still has its bytes. */
    fun left(read: HandedRead) {
        when (read.after) {
            is HandedRead, is HandedLink.End -> goneIfTaken(read)
            is HandedLink.Unlisted -> Unit
        }
    }

    private fun look() {
        val read =
            when (val at = next) {
                is HandedRead -> at
                is HandedLink.End, is HandedLink.Unlisted -> first
            }
        if (read is HandedRead) {
            next = read.after
            goneIfTaken(read)
        }
    }

    private fun goneIfTaken(read: HandedRead) {
        when (read.handed()) {
            InHand.Yes -> Unit
            InHand.No -> remove(read)
        }
    }

    private fun remove(read: HandedRead) {
        val before = read.before
        val after = read.after
        if (before is HandedRead) before.listed(before.before, after) else first = after
        if (after is HandedRead) after.listed(before, after.after)
        if (next === read) next = after
        read.unlisted()
    }

    /** Hands [each] every read listed, which it may take out. */
    private inline fun forEach(each: (HandedRead) -> Unit) {
        var at = first
        while (at is HandedRead) {
            val after = at.after
            each(at)
            at = after
        }
    }

    /** How many reads this holds: those whose caller may not have taken its bytes yet, and taken ones nothing has let go. */
    fun held(): Int {
        var held = 0
        forEach { held++ }
        return held
    }

    /** How many of them are in their caller's hand now: none once every stream has ended and every block returned. */
    fun inHand(): Int {
        var inHand = 0
        forEach { if (it.handed() == InHand.Yes) inHand++ }
        return inHand
    }

    /** At the end: the reads whose caller has not taken its bytes yet. Empties this. */
    fun atEnd(): InHandAtEnd {
        val still = InHandAtEnd()
        forEach {
            if (it.handed() == InHand.Yes) still.add(it)
            it.unlisted()
        }
        first = HandedLink.End
        next = HandedLink.End
        return still
    }

    private companion object {
        /** More than the one an [add] brings, so taken ones go faster than reads come. */
        const val LOOKS = 2
    }
}

/** The reads that were handed bytes their caller had not taken when the connection ended. Any thread, once built. */
internal class InHandAtEnd {
    private val reads = ArrayList<HandedRead>()

    fun add(read: HandedRead) {
        reads.add(read)
    }

    fun streams(): Set<QuicStreamId> = reads.mapTo(HashSet()) { it.stream }

    /** Hands [each] the stream of every read whose caller took its bytes since the end. */
    fun forEachTaken(each: (QuicStreamId) -> Unit) {
        for (read in reads) if (read.handed() == InHand.No) each(read.stream)
    }
}
