package com.ditchoom.sansio.testkit

import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.BytesEncoding
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.PlayedCall
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.ProtocolSession
import com.ditchoom.sansio.RandomSource
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.ReplaysRandomness
import com.ditchoom.sansio.Reply
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Where

/** A call the app made to a session, as the recording kept it: place [seq] of [session], [parts] what it asked. */
internal class RecordedCall(
    val session: Where.Session,
    val seq: Seq,
    val parts: CallParts,
)

/** What a replay needs of a protocol: one is made for each play, and keeps what the repeated calls were answered. */
internal interface Player {
    /** The protocol's name: a recording says which protocol made it, and is refused by another. */
    val machine: String

    /** The encoding of what the peer sends. */
    val bytesEncoding: BytesEncoding

    /** A fresh session for the recorded session [at], whose machine draws its random values from [random]. */
    fun session(
        at: Where.Session,
        random: RandomSource,
    ): Session

    /** An operation that does to [session]'s machine what the recorded [call] did. */
    fun again(
        session: Session,
        call: RecordedCall,
    ): Op

    /** What the repeated calls were answered so far, in the order they were repeated. */
    fun answers(): List<PlayedCall>
}

/** The one player of every protocol: its sessions make the machines and the calls, so nothing is written twice. */
internal class ProtocolPlayer(
    private val protocol: Protocol,
) : Player {
    private val made = HashMap<Session, ProtocolSession>()
    private val told = ArrayList<PlayedCall>()

    override val machine: String get() = protocol.name

    override val bytesEncoding: BytesEncoding get() = protocol.bytesEncoding

    @OptIn(ReplaysRandomness::class)
    override fun session(
        at: Where.Session,
        random: RandomSource,
    ): Session {
        val one = protocol.newSession { }
        return Session(one, Replaying.Off, random).also { made[it] = one }
    }

    override fun again(
        session: Session,
        call: RecordedCall,
    ): Op = made.getValue(session).replay(call.parts, Told(session, call))

    override fun answers(): List<PlayedCall> = told

    private inner class Told(
        private val session: Session,
        private val call: RecordedCall,
    ) : Reply<Any> {
        private var answered = false

        override fun ok(value: Any): Settle = tell(value)

        override fun failed(why: Failure): Settle = tell(why)

        private fun tell(answer: Any): Settle {
            if (answered) return Settle.AlreadySettled
            answered = true
            told += PlayedCall(call.session, call.seq.raw, answer)
            return session.settle(call.seq, OpResult(0))
        }
    }
}
