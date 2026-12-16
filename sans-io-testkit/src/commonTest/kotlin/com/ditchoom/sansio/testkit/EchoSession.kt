@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.Describes
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.PlayedCall
import com.ditchoom.sansio.Player
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.RecordedCall
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.Where

/**
 * A session machine that does what a protocol does with its inputs: reads 4-byte words, echoes them, keeps a word that
 * starts with `K` under a [Credit] and tells what came back, writes what ops owe, and ticks every 100 ns. Its state is its log.
 */
class EchoMachine(
    private val session: Session,
    private val log: StringBuilder,
) : Machine {
    val owed = ArrayDeque<Pair<Seq, String>>()
    private val kept = ArrayList<ByteSegments>()
    private val credit = Credit()
    private val echo = ArrayDeque<String>()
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
            val (seq, text) = owed.removeFirst()
            out.buffer().writeText(text)
            out.cut(Mark.EndOfMessage)
            check(session.settle(seq, OpResult(text.length.toLong())) == com.ditchoom.sansio.Settle.Settled)
        }
        log.append("flush@${now.raw};")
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

/** The sessions of [EchoMachine], as a player: the machine's own log is what the new code did. */
class Echoes(
    private val reconnect: Reconnect = Reconnect.Never,
) : MachineFactory,
    Player {
    val log = StringBuilder()
    private val machines = HashMap<Session, EchoMachine>()
    private val told = ArrayList<PlayedCall>()

    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine = EchoMachine(session, log).also { machines[session] = it }

    override fun verdict(end: Failure): Failure = end

    fun session(): Session = Session(this, Limits.Default, reconnect)

    /** A line to write; says what it was, so a replay can repeat it. */
    inner class Say(
        private val on: Session,
        private val session: Where.Session,
        private val text: String,
        var seq: Seq = Seq(-1),
    ) : Op(),
        Describes {
        override fun run(now: Nanos) {
            machines.getValue(on).owed.addLast(seq to text)
        }

        override fun settled(outcome: OpResult) {
            told += PlayedCall(session, seq.raw, outcome.raw)
        }

        override fun ended(end: Failure) {
            told += PlayedCall(session, seq.raw, "ended")
        }

        override fun describe(into: CallBuilder) {
            into.kind("say").text(text)
        }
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

    // ── Player ───────────────────────────────────────────────────────────────────────────────────────────────────

    override val machine: String get() = "echo/1"

    override val bytesEncoding: com.ditchoom.sansio.BytesEncoding get() = com.ditchoom.sansio.BytesEncoding.Plain

    override fun session(at: Where.Session): Session = session()

    override fun again(
        session: Session,
        call: RecordedCall,
    ): Op = Say(session, session.driven.at, call.parts.textOf(0), call.seq)

    override fun answers(): List<PlayedCall> = told
}
