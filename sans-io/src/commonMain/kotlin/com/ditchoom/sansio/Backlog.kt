package com.ditchoom.sansio

import com.ditchoom.buffer.pool.ByteSegments
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * What the reader of one flow's pieces has not read yet, said by the machine with each piece it keeps ([Inlet.keep]): how the host can tell
 * bytes that will lie a while from those a reader is about to take. One for each flow. Lane only, but for [read].
 */
@InternalSansIoApi
public class Backlog {
    /** The flow's octets that came in an earlier offer and are not read; 0 for a reader that keeps up. */
    public var unread: Long = 0L

    /** Where the host put the last bytes it moved together for this flow. The host's alone. */
    public var place: Place = Place.None

    private val kept = AtomicInt(0)

    /** The flow's pieces that its reader has neither let go of nor kept past its read, as of now. */
    public val pieces: Int get() = kept.load()

    /** The host's: one more of [pieces]. */
    public fun keeps() {
        kept.incrementAndFetch().let { }
    }

    /** The host's: one less of [pieces], before its credit is paid. Any thread. */
    public fun read() {
        kept.decrementAndFetch().let { }
    }

    /** How many bytes the host took ([Inlet.gather]) that are in no piece yet. */
    public val gathered: Int get() = place.gathered

    /** Whether [handUp] is due: enough of them for a piece, or the reader has so few pieces left that it may wait for these. */
    public val isDue: Boolean get() = place.isDue(this)

    /** The [gathered] bytes as one piece. The flow's next bytes come after it, so it is handed up before any other piece is kept, and at the end. */
    public fun handUp(credit: Credit): ByteSegments = place.handUp(this, credit)

    public interface Place {
        public val gathered: Int

        public fun isDue(of: Backlog): Boolean

        public fun handUp(
            of: Backlog,
            credit: Credit,
        ): ByteSegments

        public object None : Place {
            override val gathered: Int get() = 0

            override fun isDue(of: Backlog): Boolean = false

            override fun handUp(
                of: Backlog,
                credit: Credit,
            ): ByteSegments = throw NothingGathered()
        }
    }
}

/** A machine handed up what no host gathered. A bug in the machine. */
internal class NothingGathered : IllegalStateException()
