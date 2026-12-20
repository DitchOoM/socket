package com.ditchoom.quic.quiche.core.observe

import kotlin.jvm.JvmInline

/** What an operation names besides its connection. */
internal enum class OpTarget { Stream, Connection }

/** What a caller asked of a connection; [label] names it in a trail. */
internal enum class OpKind(
    val label: String,
    val target: OpTarget,
) {
    Read("read", OpTarget.Stream),
    ScopedRead("scoped read", OpTarget.Stream),
    Write("write", OpTarget.Stream),
    Open("open", OpTarget.Connection),
    DatagramSend("datagram send", OpTarget.Connection),
    DatagramReceive("datagram receive", OpTarget.Connection),
    DatagramBatch("datagram batch", OpTarget.Connection),
    Close("close", OpTarget.Connection),

    /** A stream's handler, which the library places: no call of the application's, but where its steps ran. */
    Handler("handler", OpTarget.Stream),
}

/** Where a submitted operation went. */
internal enum class OpPlace(
    val label: String,
) {
    /** The caller entered the free connection and runs it on its own thread. */
    InPlace("in place"),

    /** Nobody was inside: the loop was asked to run it. */
    HandedToLoop("handed to loop"),

    /** Another thread was inside and runs it before it leaves. */
    LeftForHolder("left for holder"),

    /** The stream's work was queued to run already and runs this with it. */
    Queued("queued already"),

    /** The connection had ended: it was answered with the end at once. */
    AfterEnd("after the end"),

    /** It never reached the connection: the caller met what answered it at once, such as another read still out. */
    Refused("refused at once"),
}

/** The threads a stream's handler steps run on: its connection's loop, or its endpoint's workers. */
internal enum class StreamSide { Loop, Workers }

/** The kind of thread a stage ran on. */
internal enum class OpThread(
    val label: String,
) {
    /** A thread that is no loop and is not inside a connection. */
    Caller("caller"),

    /** A loop's thread. */
    Loop("loop"),

    /** A caller's thread serving a connection in place. */
    Lane("lane"),
}

/** Whether an answer was the operation's first, which the caller takes, or came after another and is dropped. */
internal enum class Landed { First, Late }

/** What an operation that completed gave its caller. */
internal enum class OpOutcome(
    val label: String,
) {
    Data("data"),
    Finished("peer finished"),
    Reset("peer reset"),
    Written("written"),
    Opened("opened"),
    Sent("queued to send"),
    Received("received"),
    Closed("closed"),
}

/** Why an operation ended without completing. */
internal enum class OpEndWhy(
    val label: String,
) {
    DeadlinePassed("deadline passed"),
    Cancelled("cancelled"),
    ConnectionEnded("connection ended"),
    StreamClosed("stream closed"),
    FlowClosed("datagram flow closed"),
    Failed("failed"),
}

/** An operation's id within its connection and its [OpKind], in one word: id in the low 32 bits, kind above. */
@JvmInline
internal value class OpMark(
    val word: Long,
) {
    val id: Int get() = word.toInt()

    val kind: OpKind get() = OpKind.entries[(word ushr ID_BITS).toInt()]

    companion object {
        const val ID_BITS = 32

        fun of(
            id: OpId,
            kind: OpKind,
        ): OpMark = OpMark((kind.ordinal.toLong() shl ID_BITS) or (id.value.toLong() and 0xFFFFFFFFL))
    }
}

/**
 * An operation's id within its connection: all an operation object holds of its [OpMark], as its kind is its class's.
 * The mark is made from it where a stage is written, never stored.
 */
@JvmInline
internal value class OpId(
    val value: Int,
) {
    /** This operation's mark, as one of [kind]. */
    fun of(kind: OpKind): OpMark = OpMark.of(this, kind)
}
