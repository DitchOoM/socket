@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.BytesEncoding
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.Credit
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
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Reply
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.Where

/**
 * A session machine that does what a protocol does with its inputs: reads 4-byte words, echoes them, keeps a word that
 * starts with `K` under a [Credit] and tells what came back, writes what ops owe, and ticks every 100 ns. Its state is its log.
 */
class EchoMachine(
    private val log: StringBuilder,
    /** What it writes in the first turn of its link that has room, for code that answers otherwise than the recorded one did. */
    greeting: String = "",
) : Machine {
    val owed = ArrayDeque<Pair<Reply<Long>, String>>()
    private val kept = ArrayList<ByteSegments>()
    private val credit = Credit()
    private val echo = ArrayDeque(listOf(greeting).filter { it.isNotEmpty() })
    private var due = 100L

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        val b = input.bytes
        log.append("bytes@${now.raw}:${b.remaining()}/$mark;")
        while (b.remaining() >= WORD) {
            if (b[b.position()] == 'K'.code.toByte()) {
                kept += input.keep(WORD, credit)
            } else {
                echo.addLast(b.readText(WORD))
            }
        }
        return Want.atLeast(WORD.bytes)
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        val back = credit.take()
        // A turn the lane has stopped reading in is told on the wire: what the machine does with it is what a recording must keep.
        if (out.readsStarved) echo.addLast("held;")
        if (back.inWholeBytes > 0) echo.addLast("r${back.inWholeBytes};")
        if (now.raw >= due) {
            echo.addLast("tick@${now.raw};")
            due = now.raw + 100
        }
        while (echo.isNotEmpty() && out.buffer().remaining() >= echo.first().length) {
            out.buffer().writeText(echo.removeFirst())
            out.cut(Mark.EndOfMessage)
        }
        while (owed.isNotEmpty() && out.buffer().remaining() >= owed.first().second.length) {
            val (reply, text) = owed.removeFirst()
            out.buffer().writeText(text)
            out.cut(Mark.EndOfMessage)
            check(reply.ok(text.length.toLong()) == Settle.Settled)
        }
        log.append("flush@${now.raw}${if (out.readsStarved) "S" else ""};")
        return Next.wakeAt(Nanos(due))
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        log.append("end@${now.raw}:$end;")
        for (k in kept) k.close()
        kept.clear()
    }

    companion object {
        const val WORD = 4
    }
}

/** The sessions of [EchoMachine], as a protocol: the machine's own log is what the new code did. */
class Echoes(
    private val reconnect: Reconnect = Reconnect.Never,
    /** What its sessions run on, over the transport they are given. */
    private val runsOn: (Transport) -> Transport = { it },
    /** Runs as a session makes the machine of a link, in the link's first turn. */
    private val asMade: (Session) -> Unit = {},
    private val greeting: String = "",
) : Protocol("echo/1") {
    val log = StringBuilder()
    private val machines = HashMap<Session, EchoMachine>()
    private val told = ArrayList<PlayedCall>()

    override val bytesEncoding: BytesEncoding get() = BytesEncoding.Plain

    override fun newSession(onMessage: (Any) -> Unit): ProtocolSession = Mine()

    fun session(): Session = Session(Mine(), Replaying.Off)

    /** What the app was told, live. */
    fun answers(): List<PlayedCall> = told

    private inner class Mine : ProtocolSession {
        lateinit var machine: EchoMachine

        override val reconnect: Reconnect get() = this@Echoes.reconnect

        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine =
            EchoMachine(log, greeting).also {
                machine = it
                machines[session] = it
                asMade(session)
            }

        override fun verdict(end: Failure): Failure = end

        override fun transport(to: Transport): Transport = runsOn(to)

        override fun replay(
            call: CallParts,
            reply: Reply<Any>,
        ): Op = Repeated(this, call.textOf(0), reply)
    }

    /** A line to write; says what it was, so a replay can repeat it. */
    @OptIn(InternalSansIoApi::class)
    inner class Say(
        private val on: Session,
        private val session: Where.Session,
        private val text: String,
        var seq: Seq = Seq(-1),
    ) : Op(),
        Reply<Long> {
        override fun run(now: Nanos) {
            machines.getValue(on).owed.addLast(this to text)
        }

        override fun ok(value: Long): Settle = on.settle(seq, OpResult(value))

        override fun failed(why: Failure): Settle = Settle.AlreadySettled

        override fun settled(outcome: OpResult) {
            told += PlayedCall(session, seq.raw, outcome.raw)
        }

        override fun ended(end: Failure) {
            told += PlayedCall(session, seq.raw, "ended")
        }

        override fun save(into: CallBuilder) {
            into.kind("say").text(text)
        }
    }

    /** A recorded line, asked again of a session's machine. */
    @OptIn(InternalSansIoApi::class)
    private inner class Repeated(
        private val mine: Mine,
        private val text: String,
        private val reply: Reply<Any>,
    ) : Op(),
        Reply<Long> {
        override fun run(now: Nanos) {
            mine.machine.owed.addLast(this to text)
        }

        override fun ok(value: Long): Settle = reply.ok(value)

        override fun failed(why: Failure): Settle = reply.failed(why)

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: Failure) {
            val _ = reply.failed(end)
        }

        override fun save(into: CallBuilder) = Unit
    }

    /** Places and submits a line to write on [session]. */
    fun say(
        session: Session,
        text: String,
    ): Seq {
        val op = Say(session, session.driven.at, text)
        session.reserve(op, { error("full") }, { error("ended") }) { op.seq = it }
        val _ = session.submit(op.seq)
        return op.seq
    }
}
