package com.ditchoom.websocket.conformance

/**
 * One Autobahn|Testsuite case id: "2.5" ([Flat]) or "6.4.3" ([Grouped]). Typed, so a ledger matches ids exactly and a
 * row for "6.4" cannot be written by mistake.
 */
internal sealed interface AutobahnId : Comparable<AutobahnId> {
    val parts: List<Int>

    val text: String get() = parts.joinToString(".")

    override fun compareTo(other: AutobahnId): Int {
        val a = parts
        val b = other.parts
        for (i in 0 until minOf(a.size, b.size)) {
            val c = a[i].compareTo(b[i])
            if (c != 0) return c
        }
        return a.size.compareTo(b.size)
    }

    /** A case directly under its section: 2.1, 5.20. */
    data class Flat(
        val section: Int,
        val case: Int,
    ) : AutobahnId {
        override val parts: List<Int> get() = listOf(section, case)
    }

    /** A case under a sub-group: 1.1.8, 6.4.3, 7.13.2, 10.1.1. */
    data class Grouped(
        val section: Int,
        val sub: Int,
        val case: Int,
    ) : AutobahnId {
        override val parts: List<Int> get() = listOf(section, sub, case)
    }

    companion object {
        fun of(text: String): AutobahnId {
            val p = text.split('.').map { it.toInt() }
            return when (p.size) {
                2 -> Flat(p[0], p[1])
                3 -> Grouped(p[0], p[1], p[2])
                else -> throw IllegalArgumentException("not an Autobahn case id: $text")
            }
        }
    }
}

/** Bytes with value equality, so an event holding them compares the way Autobahn compares its received list. */
internal class Bytes(
    val b: ByteArray,
) {
    val size: Int get() = b.size

    override fun equals(other: Any?): Boolean = other is Bytes && b.contentEquals(other.b)

    override fun hashCode(): Int = b.contentHashCode()

    override fun toString(): String =
        if (b.size <= 24) "0x" + b.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') } else "${b.size} B"

    companion object {
        val None = Bytes(ByteArray(0))
    }
}

/** What the fuzzingserver writes, in order. */
internal sealed interface Step {
    /** A frame as `sendFrame` writes it (server frames are never masked); [closing] marks `sendClose`/`sendCloseFrame`. */
    class Frame(
        val opcode: Int,
        val payload: Bytes = Bytes.None,
        val fin: Boolean = true,
        val rsv: Int = 0,
        /** The case's own `chopsize`: the frame goes out in writes of this many bytes. */
        val chop: Int? = null,
        val closing: Boolean = false,
    ) : Step

    /** Bytes written as they are (`beginMessageFrame` / `sendMessageFrameData`). */
    class Raw(
        val bytes: Bytes,
    ) : Step

    /**
     * `continueLater`: what follows runs only while the connection is still open when the delay is over (the
     * fuzzingserver's `state == STATE_OPEN` check). A [tag] is the case's own `("timeout", tag)` event.
     */
    class Pause(
        val tag: String?,
    ) : Step
}

/** What happens once the steps are done. */
internal enum class Tail {
    /** `killAfter`, or nothing: the server drops the connection. */
    Drop,

    /** `closeAfter`: the server sends an empty close frame if the connection is still open. */
    CloseAfter,
}

/** An entry of Autobahn's `received` list: what the client sent back. */
internal sealed interface Ev {
    data class Msg(
        val binary: Boolean,
        val payload: Bytes,
    ) : Ev

    data class Pong(
        val payload: Bytes,
    ) : Ev

    data class Ping(
        val payload: Bytes,
    ) : Ev

    data class Timeout(
        val tag: String,
    ) : Ev

    /** A message too big to keep, by its [length] and its FNV-1a [hash] ([DIGEST_BASIS]). */
    data class Digest(
        val binary: Boolean,
        val length: Long,
        val hash: Long,
    ) : Ev
}

/** The close half of a case's expectation (`expectedClose`). */
internal sealed interface CloseExpect {
    /** Autobahn reports INFORMATIONAL: the spec leaves the outcome open, whatever happens passes. */
    data object Informational : CloseExpect

    /**
     * @property closedByMe the fuzzingserver sent the first close frame (true) or the client failed the connection.
     * @property codes the close codes the client may answer with (an empty answer is always allowed).
     * @property requireClean the client must complete the close handshake.
     * @property failFast UTF-8 cases: a client that closes late, or never, did not notice the invalid text.
     */
    data class Required(
        val closedByMe: Boolean,
        val codes: List<Int>,
        val requireClean: Boolean,
        val failFast: Boolean = false,
    ) : CloseExpect
}

/** `expected[OK]`, `expected[NON_STRICT]` (an acceptable alternative each) and `expectedClose`. */
internal class Expect(
    val ok: List<Ev>,
    val nonStrict: List<List<Ev>>,
    val close: CloseExpect,
)

/** One Autobahn case as data: a typed id, the byte script, the expected verdict. */
internal class AutobahnRow(
    val id: AutobahnId,
    val what: String,
    val steps: List<Step>,
    val tail: Tail,
    /** False where the case sets `suppressClose`: it does its own closing. */
    val autoClose: Boolean,
    val expect: Expect,
    /** A message of megabytes, generated and checked by hash, not held as steps and events. */
    val bulk: Bulk? = null,
    /** A case of compressed messages (12, 13): the echoes are inflated and judged by hash. */
    val deflate: Deflated? = null,
)

/**
 * One text or binary message of [length] bytes cut from [pattern] (a repeating payload, generated once and shared by every
 * row), written in one frame or in frames of [fragment] bytes, each frame in writes of [chop] bytes.
 */
internal class Bulk(
    val binary: Boolean,
    val pattern: ByteArray,
    val length: Int,
    val fragment: Int?,
    val chop: Int?,
)
