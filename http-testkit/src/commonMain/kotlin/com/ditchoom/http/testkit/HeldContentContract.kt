package com.ditchoom.http.testkit

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.bytes
import com.ditchoom.http.HttpVersion
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What came of one [HeldContentRig.offer]. */
public class HeldContent(
    /** What the peer had got rid of when nothing more moved, nobody having read any of it: its framing and its own queue may count too. */
    public val taken: ByteCount,
    /** What was read of it in the end. */
    public val read: ByteCount,
)

/** One side of a version's connection, client or server, whose application does not read, and a peer that sends as long as it may. */
public interface HeldContentRig {
    public val version: HttpVersion

    /** The most content one message that nobody reads may take in, by this side's settings: its window, or its connection's bound. */
    public val bound: ByteCount

    /** What the peer itself may take over beyond that before its write waits. */
    public val peersQueue: ByteCount

    /**
     * The peer sends a message of [content] bytes in writes of [each]. The application has its head and reads nothing until nothing moves
     * any more, then it reads to the end.
     */
    public suspend fun offer(
        content: ByteCount,
        each: ByteCount,
    ): HeldContent
}

/**
 * Content nobody reads is held up to a bound and no further, and none of it is lost: the same rows for the client and the server side of
 * every HTTP version. A side's tests make one with its [HeldContentRig] and call each row from a test of the same name.
 */
public class HeldContentContract(
    private val rig: HeldContentRig,
) {
    private suspend fun offered(
        times: Int,
        each: ByteCount,
    ) {
        val content = (rig.bound.inWholeBytes * times).bytes
        val came = rig.offer(content, each)
        // A sixteenth for the framing around the content.
        val most = rig.bound.inWholeBytes / 16 * 17 + rig.peersQueue.inWholeBytes
        assertTrue(came.taken.inWholeBytes <= most, "${rig.version}: ${came.taken} of $content were taken in with a bound of ${rig.bound}")
        assertEquals(content, came.read, "${rig.version}: read on, all of it comes")
    }

    public suspend fun contentNobodyReadsIsTakenUpToItsBoundAndComesWholeOnceItIsRead(): Unit = offered(times = 6, each = 16.KiB)

    public suspend fun contentInSmallWritesIsTakenUpToTheSameBound(): Unit = offered(times = 3, each = 700.bytes)
}
