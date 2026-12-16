@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.http.AnsweredBy
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpCalls
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.BytesEncoding
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.Describes
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.PlayedCall
import com.ditchoom.sansio.Player
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.RecordedCall
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Where

/**
 * Plays a recording of HTTP/1.1 client connections on the test kit: each recorded connection gets a fresh [H1Client] with
 * [settings], and the requests recorded on it are sent again, at the times they were, for the new code to answer.
 *
 * ```
 * replayTest(file, HttpReplay()) { played -> played.assertFollowed() }
 * ```
 *
 * What is replayed is each connection's machine, not the pool above it: the recording holds the bytes each connection read and
 * wrote and the requests that were sent on it, so a change in the connection's parsing or framing shows as the first
 * difference; a change in how the pool picks a connection does not.
 */
@ExperimentalHttpApi
public class HttpReplay(
    private val memory: BufferFactory,
    private val settings: H1Settings = H1Settings.Default,
    /** Where the fields of the requests and a connection's own tables come from; nobody gives them back, so a factory that counts leaks is not meant for them. */
    private val heads: BufferFactory = memory,
) : Player {
    private val told = ArrayList<PlayedCall>()
    private val clients = HashMap<Session, H1Client>()

    override val machine: String get() = MACHINE

    override val bytesEncoding: BytesEncoding get() = BytesEncoding.Plain

    override fun contentParts(call: RecordedCall): IntRange = HttpCalls.contentParts(call.parts)

    override fun session(at: Where.Session): Session =
        Session(
            object : MachineFactory {
                override fun machine(
                    session: Session,
                    link: LinkAttempt,
                ): Machine = H1Client(settings).also { clients[session] = it }

                override fun verdict(end: Failure): Failure = end
            },
            Limits.Default.withMaxInFlightOps(1),
            Reconnect.Never,
        )

    override fun again(
        session: Session,
        call: RecordedCall,
    ): Op {
        val request = HttpCalls.read(call.parts, heads)
        return Send(session, call, request.head, request.pieces, call.parts.kind)
    }

    override fun answers(): List<PlayedCall> = told

    private inner class Send(
        private val session: Session,
        private val call: RecordedCall,
        private val head: com.ditchoom.http.RequestHead,
        private val pieces: List<String>,
        private val kind: String,
    ) : Op(),
        Describes {
        private val events =
            AnsweredBy<ReceivedResponse> { text ->
                told += PlayedCall(call.session, call.seq.raw, text)
                val _ = session.settle(call.seq, OpResult(0))
            }

        override fun run(now: Nanos) {
            val content = HttpCalls.content(pieces, memory)
            val _ = clients.getValue(session).send(head, content, events)
        }

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: Failure) {
            told += PlayedCall(call.session, call.seq.raw, "ended $end")
        }

        override fun describe(into: CallBuilder) = HttpCalls.describe(into, kind, head, pieces)
    }

    public companion object {
        /** The call kind a client's request is recorded as: what an operation that sends one passes to [HttpCalls.describe]. */
        public const val SEND: String = "h1.send"
        internal const val UPGRADE: String = "h1.upgrade"
        internal const val MACHINE: String = "http1-client/1"
    }
}
