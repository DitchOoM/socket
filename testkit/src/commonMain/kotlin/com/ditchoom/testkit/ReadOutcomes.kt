package com.ditchoom.testkit

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.WriteResult

/** The bytes of a read that got some, or null for one that ended or timed out; a test's way to branch on a read. */
public fun Outcome<ReadBuffer>.bufferOrNull(): ReadBuffer? = fold({ it }, { null })

/** The bytes of a read the test expects to have got some; fails the test with what the read ended with. */
public fun Outcome<ReadBuffer>.buffer(): ReadBuffer = fold({ it }, { throw AssertionError("expected bytes, the read ended with $it") })

/** The bytes a write took, zero for one that timed out; a write that ended fails the test. */
public fun WriteResult.wroteBytes(): Int =
    when (this) {
        is WriteResult.Wrote -> count
        is WriteResult.TimedOut, WriteResult.NothingToWrite -> 0
        is WriteResult.Ended -> throw AssertionError("expected a write, the stream ended with $end")
    }

/** Whether the read ended with the peer finishing in order. */
public fun Outcome<ReadBuffer>.isPeerFinished(): Boolean = fold({ false }, { it === End.PeerFinished })

/** The peer's reset a read ended with, or null for a read that got bytes or ended another way. */
public fun Outcome<ReadBuffer>.peerResetOrNull(): End.PeerReset? = fold({ null }, { it as? End.PeerReset })

/** Whether the read ended with the peer's reset, whatever its code. */
public fun Outcome<ReadBuffer>.isPeerReset(): Boolean = peerResetOrNull() != null
