@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.sansio

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.replaycheck.ReplayRig

/**
 * A small session machine that does what a protocol does with its inputs: reads 4-byte words, echoes them, keeps a word that
 * starts with `K` under a [Credit] and tells what came back, writes what ops owe, and ticks every 100 ns on the clock it is
 * given. Its state is its [log].
 */
internal class EchoMachine(
    private val session: Session,
    private val log: StringBuilder,
) : Machine {
    val owed = ArrayDeque<Pair<Seq, String>>()
    val kept = ArrayList<ByteSegments>()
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
        return Want.atLeast((WORD - b.remaining()).coerceAtLeast(1).bytes)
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
            val text = echo.removeFirst()
            out.buffer().writeText(text)
            out.cut(Mark.EndOfMessage)
        }
        while (owed.isNotEmpty() && out.buffer().remaining() >= owed.first().second.length) {
            val (seq, text) = owed.removeFirst()
            out.buffer().writeText(text)
            out.cut(Mark.EndOfMessage)
            check(session.settle(seq, OpResult(text.length.toLong())) == Settle.Settled)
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
}

/** The op of [EchoMachine]: a line to write. It says what it was, so a replay can repeat it. */
internal class Say(
    private val machines: EchoMachines,
    private val text: String,
) : Op() {
    var seq = Seq(-1)

    override fun run(now: Nanos) {
        machines.current.owed.addLast(seq to text)
    }

    override fun settled(outcome: OpResult) {
        machines.log.append("settled ${seq.raw}=${outcome.raw};")
    }

    override fun ended(end: Failure) {
        machines.log.append("ended ${seq.raw};")
    }

    override fun save(into: CallBuilder) {
        into.kind("say").text(text)
    }
}

/** An op that does not say what it was. */
internal class Mute : Op() {
    override fun save(into: CallBuilder) = Unit

    override fun run(now: Nanos) = Unit

    override fun settled(outcome: OpResult) = Unit

    override fun ended(end: Failure) = Unit
}

internal class EchoMachines(
    private val runsOn: (Transport) -> Transport = { it },
) : MachineFactory {
    override fun transport(to: Transport): Transport = runsOn(to)

    val log = StringBuilder()
    private val built = ArrayList<EchoMachine>()
    val current: EchoMachine get() = built.last()

    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine = EchoMachine(session, log).also { built += it }

    override fun verdict(end: Failure): Failure = end
}

/** A fresh session of [EchoMachine], and what a replay needs of it. */
internal class Echo(
    reconnect: Reconnect = Reconnect.Never,
    runsOn: (Transport) -> Transport = { it },
) {
    val machines = EchoMachines(runsOn)
    val session = Session(machines, Limits.Default, reconnect)
    val rig = ReplayRig(session, { seq, call -> Say(machines, call.textOf(0)).also { it.seq = seq } }) { machines.log.toString() }

    /** Places and submits a line to write. */
    fun say(text: String): Seq {
        val op = Say(machines, text)
        session.reserve(op, { error("full") }, { error("ended") }) { op.seq = it }
        val _ = session.submit(op.seq)
        return op.seq
    }
}

internal const val WORD = 4
