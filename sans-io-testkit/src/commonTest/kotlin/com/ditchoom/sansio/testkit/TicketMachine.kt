@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.BytesEncoding
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.PlayedCall
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.ProtocolSession
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Reply
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Want

/**
 * An app's own session machine, with a bug that can be planted. The peer sends lines, `TICKET 12` or a bare number; the
 * machine adds them up and writes `OK` for each; the app asks [Total] once, and the machine answers it when the peer has
 * finished.
 *
 * The planted bug: a line the read cut in two is counted as it stands. `TICKET 12` then `34` adds 12 and 34 where the peer
 * meant 1234. The fixed machine waits for the end of the line.
 */
class TicketMachine(
    private val bug: Boolean,
    private val broken: () -> Unit = {},
) : Machine {
    private var sum = 0L
    private var owed = 0
    private val asked = ArrayList<Reply<Long>>()
    private var peerFinished = false

    fun ask(reply: Reply<Long>) {
        asked += reply
    }

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        val b = input.bytes
        while (b.remaining() > 0) {
            var end = -1
            for (i in b.position() until b.limit()) {
                if (b[i] == '\n'.code.toByte()) {
                    end = i
                    break
                }
            }
            val length =
                if (end >= 0) {
                    end - b.position()
                } else if (bug) {
                    b.remaining()
                } else {
                    break
                }
            val line = b.readText(length)
            if (end >= 0) b.position(b.position() + 1)
            val value = line.substringAfter("TICKET ").trim().toLongOrNull() ?: continue
            if (end < 0) broken()
            sum += value
            owed++
        }
        if (mark == Mark.Finished) peerFinished = true
        return Want.More
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        while (owed > 0 && out.buffer().remaining() >= OK.length) {
            out.buffer().writeText(OK)
            out.cut(Mark.EndOfMessage)
            owed--
        }
        if (peerFinished && owed == 0) {
            for (reply in asked) {
                val _ = reply.ok(sum)
            }
            asked.clear()
        }
        if (peerFinished && owed == 0) out.cut(Mark.Finished)
        return Next.Idle
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) = Unit

    private companion object {
        const val OK = "OK\n"
    }
}

/** The sessions of a [TicketMachine], and what the app was told. */
class Tickets(
    private val bug: Boolean,
) : Protocol("tickets/1") {
    lateinit var current: TicketMachine
        private set
    private val machines = HashMap<Session, TicketMachine>()
    private val told = ArrayList<PlayedCall>()

    /** How many lines a machine counted as they stood, cut in two by a read: what the planted bug does. Zero for the fixed machine. */
    var broken: Int = 0
        private set

    /** How many lines were counted as they stood since this was last asked, and none since. */
    fun takeBroken(): Int = broken.also { broken = 0 }

    /** Plain, unless a test says a layer encodes what the peer sends. */
    var encoding: BytesEncoding = BytesEncoding.Plain

    override val bytesEncoding: BytesEncoding get() = encoding

    /** A recorded call's byte parts after the first (its note) are its body. */
    override fun contentParts(call: CallParts): IntRange = 1 until call.partCount

    override fun newSession(onMessage: (Any) -> Unit): ProtocolSession = Mine()

    /** A session that records nothing; the transport it runs on decides. */
    fun session(): Session = Session(Mine(), Replaying.Off)

    /** What the app was told, live. */
    fun answers(): List<PlayedCall> = told

    private inner class Mine : ProtocolSession {
        lateinit var machine: TicketMachine

        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine =
            TicketMachine(bug) { broken++ }.also {
                machine = it
                current = it
                machines[session] = it
            }

        override fun verdict(end: Failure): Failure = end

        override fun replay(
            call: CallParts,
            reply: Reply<Any>,
        ): Op = Repeated(this, reply)
    }

    /** The app's one call: what the peer's tickets add up to. */
    @OptIn(InternalSansIoApi::class)
    inner class Total(
        private val session: Session,
        private val place: Seq,
        private val note: String = "",
        private val body: List<String> = emptyList(),
    ) : Op(),
        Reply<Long> {
        override fun run(now: Nanos) = machines.getValue(session).ask(this)

        override fun ok(value: Long): Settle = session.settle(place, OpResult(value))

        override fun failed(why: Failure): Settle = Settle.AlreadySettled

        override fun settled(outcome: OpResult) {
            told += PlayedCall(session.driven.at, place.raw, outcome.raw)
        }

        override fun ended(end: Failure) {
            told += PlayedCall(session.driven.at, place.raw, "Failed($end)")
        }

        override fun save(into: CallBuilder) {
            into.kind("total")
            if (note.isNotEmpty()) into.text(note)
            for (piece in body) into.text(piece)
        }
    }

    /** A recorded total, asked again of a session's machine. */
    @OptIn(InternalSansIoApi::class)
    private inner class Repeated(
        private val mine: Mine,
        private val reply: Reply<Any>,
    ) : Op(),
        Reply<Long> {
        override fun run(now: Nanos) = mine.machine.ask(this)

        override fun ok(value: Long): Settle = reply.ok(value)

        override fun failed(why: Failure): Settle = reply.failed(why)

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: Failure) {
            val _ = reply.failed(end)
        }

        override fun save(into: CallBuilder) = Unit
    }
}
