@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.BytesEncoding
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.Due
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.ProtocolSession
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecide
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.Reply
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionStore
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.StorePlace
import com.ditchoom.sansio.Submit
import com.ditchoom.sansio.Want

/**
 * A protocol whose messages wait for a link: each holds its bytes, may expire, and is appended to a store when there is one. A link
 * writes it and settles it with its length. What happens to a message is in its [Post.log]; what the store saw in [Journal.log].
 */
class Posts(
    val memory: BufferFactory,
    private val kept: Journal = Journal.Nothing,
    override val limits: Limits = Limits.Default,
    override val reconnect: Reconnect = every(SECOND),
) : ProtocolSession {
    private val owed = ArrayDeque<Post>()

    /** Runs once, inside the next message's `offline`: where a test makes something happen in the middle of a pass. */
    var inThePass: () -> Unit = {}

    /** The messages as each pass asked them. */
    val asked = ArrayList<String>()

    override val store: SessionStore get() = kept

    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine = Writer()

    override fun verdict(end: Failure): Failure = end

    override fun replay(
        call: CallParts,
        reply: Reply<Any>,
    ): Op = Post(Again(reply), call.textOf(0), if (call.number(0) < 0) Due.Never else Due.at(Nanos(call.number(0))))

    /** Puts [text] in the session's queue: the message, placed and submitted. */
    fun post(
        session: Session,
        text: String,
        expires: Due = Due.Never,
    ): Post {
        val live = Live(session)
        val post = Post(live, text, expires)
        session.reserve(post, { throw AssertionError("full") }, { throw AssertionError("ended $it") }) { live.seq = it }
        check(session.submit(post.seq) == Submit.Queued)
        return post
    }

    /** Who a message answers: its session, or the replay that repeats it. */
    interface Asker {
        val seq: Seq

        fun settle(outcome: Long): Settle

        fun storing(): StorePlace
    }

    private class Live(
        private val session: Session,
    ) : Asker {
        override var seq = Seq(-1)

        override fun settle(outcome: Long): Settle = session.settle(seq, OpResult(outcome))

        override fun storing(): StorePlace = session.storing(seq)
    }

    private class Again(
        private val reply: Reply<Any>,
    ) : Asker {
        override val seq: Seq get() = throw IllegalStateException("a repeated call knows no place")

        override fun settle(outcome: Long): Settle = reply.ok(outcome)

        override fun storing(): StorePlace = reply.storing()
    }

    inner class Post(
        private val asker: Asker,
        val text: String,
        private val expires: Due,
    ) : Op() {
        val seq: Seq get() = asker.seq
        val log = StringBuilder()
        private val bytes: PlatformBuffer = memory.allocate(text.length.bytes).also { it.writeText(text) }
        private var stage = Stage.New

        override fun offline(now: Nanos): Due {
            asked += "$text@${now.raw / SECOND}"
            val happens = inThePass
            inThePass = {}
            happens()
            val late = expires.fold({ false }, { it.raw <= now.raw })
            if (late || stage == Stage.NotKept) {
                val how = if (late) EXPIRED else NOT_KEPT
                log.append(if (asker.settle(how) == Settle.Settled) "" else "settled too late;")
                return Due.Never
            }
            if (stage == Stage.New && kept !== Journal.Nothing) {
                stage = Stage.Appending
                // The bytes are read here: a cancel must not have given them back.
                bytes.resetForRead()
                kept.append("+${bytes.readText(bytes.remaining())}", asker.storing())
            }
            return expires
        }

        override fun stored(
            how: Settlement,
            now: Nanos,
        ) {
            stage = if (how == Settlement.Done) Stage.Kept else Stage.NotKept
            log.append("stored $how;")
        }

        override fun cancelled(now: Nanos) {
            log.append("cancelled;")
            if (stage != Stage.New) kept.remove("-$text")
        }

        override fun released() {
            log.append("released;")
            bytes.freeNativeMemory()
        }

        override fun run(now: Nanos) {
            log.append("run;")
            owed.addLast(this)
        }

        /** The link wrote it. */
        fun written(): Settle = asker.settle(text.length.toLong())

        override fun settled(outcome: OpResult) {
            log.append("settled ${outcome.raw};")
        }

        override fun ended(end: Failure) {
            log.append("ended $end;")
        }

        override fun save(into: CallBuilder) {
            val _ = into.kind("post").number(expires.fold({ -1L }, { it.raw })).text(text)
        }
    }

    private enum class Stage { New, Appending, Kept, NotKept }

    private inner class Writer : Machine {
        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            input.bytes.position(input.bytes.limit())
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            while (owed.isNotEmpty() && out.buffer().remaining() >= owed.first().text.length) {
                val post = owed.removeFirst()
                out.buffer().writeText(post.text)
                check(post.written() == Settle.Settled)
            }
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    companion object {
        const val SECOND = 1_000_000_000L
        const val EXPIRED = -1L
        const val NOT_KEPT = -2L

        /** Dials again [nanos] after every end. */
        fun every(nanos: Long): Reconnect =
            Reconnect.with(ReconnectDecide { _, _, now -> ReconnectDecision.retryAt(Nanos(now.raw + nanos)) })
    }
}

/** A store that keeps lines: what was appended or removed, and `|` where a pass was committed that had something in it. */
open class Journal : SessionStore {
    val log = StringBuilder()
    val places = ArrayList<StorePlace>()
    var commits = 0
        private set

    /** When it wants the lane next. */
    var due: Due = Due.Never
    private var pending = false

    open fun append(
        record: String,
        place: StorePlace,
    ) {
        log.append(record)
        places += place
        pending = true
    }

    fun remove(record: String) {
        log.append(record)
        pending = true
    }

    override fun endOfPass(now: Nanos): Due {
        commits++
        if (pending) log.append('|')
        pending = false
        return due
    }

    /** No store: a protocol without one. */
    object Nothing : Journal()
}

/** [Posts] as a recording plays it: [sessions] are the ones the replay made. */
class PostsProtocol(
    private val memory: BufferFactory,
    private val journal: () -> Journal,
) : Protocol("posts/1") {
    val sessions = ArrayList<Posts>()

    override val bytesEncoding: BytesEncoding get() = BytesEncoding.Plain

    override fun newSession(onMessage: (Any) -> Unit): ProtocolSession = Posts(memory, journal()).also { sessions += it }
}
