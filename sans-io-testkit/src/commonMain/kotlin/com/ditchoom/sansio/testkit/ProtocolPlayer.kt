package com.ditchoom.sansio.testkit

import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.PlayedCall
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.ProtocolSession
import com.ditchoom.sansio.RandomSource
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.ReplaysRandomness
import com.ditchoom.sansio.Reply
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.StorePlace
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Where

/** A call the app made to a session, as the recording kept it: place [seq] of [session], [parts] what it asked. */
internal class RecordedCall(
    val session: Where.Session,
    val seq: Seq,
    val parts: CallParts,
)

/** What a replay needs of a protocol: one is made for each play, and keeps what the repeated calls were answered. */
internal interface Player {
    /**
     * A fresh session for the recorded session [at], whose machine draws its random values from [random] and whose reconnect plan says first
     * what the recorded one [decided].
     */
    fun session(
        at: Where.Session,
        random: RandomSource,
        decided: List<ReconnectDecision>,
    ): Session

    /** An operation that does to [session]'s machine what the recorded [call] did. */
    fun again(
        session: Session,
        call: RecordedCall,
    ): Op

    /** Whether [session] runs on a transport of its protocol's own making ([MachineFactory.transport][com.ditchoom.sansio.MachineFactory.transport]). */
    fun wraps(session: Session): Boolean

    /** The protocol of [session] hears again what it told its recording. */
    fun told(
        session: Session,
        event: CallParts,
    )

    /** The app gave place [seq] of [session]'s ring [ring] back. */
    fun handled(
        session: Session,
        ring: Int,
        seq: Seq,
        how: Settlement,
    ): Settle

    /** The name of the protocol that plays the recorded session [at]. */
    fun nameOf(at: Where.Session): String

    /** What the repeated calls were answered so far, in the order they were repeated. */
    fun answers(): List<PlayedCall>
}

/**
 * The one player of every protocol: its sessions make the machines and the calls, so nothing is written twice. [protocolOf] says
 * which protocol plays the session of a recording: one for a recording of one protocol, the connection's own for a file that holds several.
 */
internal class ProtocolPlayer(
    private val protocolOf: (Where.Session) -> Protocol,
) : Player {
    constructor(protocol: Protocol) : this({ protocol })

    /** [of], noting whether it makes a transport of its own. */
    private class Watched(
        private val of: ProtocolSession,
        decided: List<ReconnectDecision>,
    ) : ProtocolSession by of {
        @OptIn(InternalSansIoApi::class)
        override val reconnect: Reconnect = of.reconnect.sayingFirst(decided)

        var wraps = false
            private set

        override fun transport(to: Transport): Transport = of.transport(to).also { wraps = it !== to }
    }

    private val made = HashMap<Session, Watched>()
    private val names = HashMap<Where.Session, String>()
    private val told = ArrayList<PlayedCall>()

    @OptIn(ReplaysRandomness::class)
    override fun session(
        at: Where.Session,
        random: RandomSource,
        decided: List<ReconnectDecision>,
    ): Session {
        val protocol = protocolOf(at)
        names[at] = protocol.name
        val one = Watched(protocol.newSession { }, decided)
        return Session(one, Replaying.Off, random).also {
            made[it] = one
            one.replayedIn(it)
        }
    }

    override fun wraps(session: Session): Boolean = made.getValue(session).wraps

    override fun told(
        session: Session,
        event: CallParts,
    ) = made.getValue(session).told(event)

    override fun handled(
        session: Session,
        ring: Int,
        seq: Seq,
        how: Settlement,
    ): Settle = made.getValue(session).handled(session, ring, seq, how)

    override fun nameOf(at: Where.Session): String = names.getValue(at)

    override fun again(
        session: Session,
        call: RecordedCall,
    ): Op = made.getValue(session).replay(call.parts, Told(session, call))

    override fun answers(): List<PlayedCall> = told

    @OptIn(InternalSansIoApi::class)
    private inner class Told(
        private val session: Session,
        private val call: RecordedCall,
    ) : Reply<Any> {
        private var answered = false

        override fun ok(value: Any): Settle = tell(value)

        override fun failed(why: Failure): Settle = tell(why)

        override fun storing(): StorePlace = session.storing(call.seq)

        private fun tell(answer: Any): Settle {
            if (answered) return Settle.AlreadySettled
            answered = true
            told += PlayedCall(call.session, call.seq.raw, answer)
            return session.settle(call.seq, OpResult(0))
        }
    }
}
