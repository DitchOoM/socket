@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.http.AnsweredBy
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpCalls
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.Scheme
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
 * Plays a recording of HTTP/2 client connections on the test kit: each recorded connection gets a fresh [H2Client] with
 * [settings], and the requests recorded on it are sent again, at the times they were, for the new code to answer.
 *
 * ```
 * replayTest(file, Http2Replay()) { played -> played.assertFollowed() }
 * ```
 *
 * What is replayed is each connection's machine, not the pool above it: the recording holds the bytes each connection read and
 * wrote and the requests that were sent on it, so a change in the connection's parsing or framing shows as the first
 * difference; a change in how the pool picks a connection does not.
 */
@ExperimentalHttpApi
public class Http2Replay(
    private val memory: BufferFactory,
    private val settings: H2Settings = H2Settings.Default,
    private val scheme: Scheme = Scheme.Https,
    /** Where the fields of the requests and a connection's own tables come from; nobody gives them back, so a factory that counts leaks is not meant for them. */
    private val heads: BufferFactory = memory,
) : Player {
    private val told = ArrayList<PlayedCall>()
    private val clients = HashMap<Session, H2Client>()

    override val machine: String get() = MACHINE

    override val bytesEncoding: BytesEncoding get() = BytesEncoding.Layer("HPACK")

    override fun contentParts(call: RecordedCall): IntRange = HttpCalls.contentParts(call.parts)

    override fun session(at: Where.Session): Session =
        Session(
            object : MachineFactory {
                override fun machine(
                    session: Session,
                    link: LinkAttempt,
                ): Machine = H2Client(settings, scheme, heads).also { clients[session] = it }

                override fun verdict(end: Failure): Failure = end
            },
            Limits.Default,
            Reconnect.Never,
        )

    override fun again(
        session: Session,
        call: RecordedCall,
    ): Op {
        val request = HttpCalls.read(call.parts, heads)
        return Send(session, call, request.head, request.pieces)
    }

    override fun answers(): List<PlayedCall> = told

    private inner class Send(
        private val session: Session,
        private val call: RecordedCall,
        private val head: com.ditchoom.http.RequestHead,
        private val pieces: List<String>,
    ) : Op(),
        Describes {
        private val events =
            AnsweredBy<ReceivedHead> { text ->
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

        override fun describe(into: CallBuilder) = HttpCalls.describe(into, SEND, head, pieces)
    }

    public companion object {
        /** The call kind a client's request is recorded as: what an operation that sends one passes to [HttpCalls.describe]. */
        public const val SEND: String = "h2.send"
        internal const val MACHINE: String = "http2-client/1"
    }
}
