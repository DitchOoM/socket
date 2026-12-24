package com.ditchoom.sansio.testkit

import com.ditchoom.sansio.Abandoned
import com.ditchoom.sansio.CloseAsked
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.Leaving
import com.ditchoom.sansio.LinkFact
import com.ditchoom.sansio.LinkNumber
import com.ditchoom.sansio.MessageHandled
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.QueuedCancelled
import com.ditchoom.sansio.Released
import com.ditchoom.sansio.ReplayFact
import com.ditchoom.sansio.Reserved
import com.ditchoom.sansio.StoreAnswered
import com.ditchoom.sansio.Submitted
import com.ditchoom.sansio.UploadEnded
import com.ditchoom.sansio.UploadRefused
import com.ditchoom.sansio.UploadSent
import kotlin.jvm.JvmInline

/** The link a session is on in a replay. */
internal sealed interface Held {
    /** None: it dials, waits, is over, or has left the last one. */
    object Nothing : Held

    class By(
        val number: LinkNumber,
        val link: ReplayLink,
    ) : Held
}

/** Which machine gave an answer: the session's own (an offline pass), or that of the link numbered so in the replay. */
internal sealed interface Source {
    object Session : Source

    @JvmInline
    value class Link(
        val number: Int,
    ) : Source

    /** A link of the recording that the replay never opened. */
    @JvmInline
    value class NeverOpened(
        val recorded: Int,
    ) : Source
}

/** The machine that gave [answer] in the replay. */
internal fun source(answer: ReplayFact): Source = if (answer is LinkFact) Source.Link(answer.link.raw) else Source.Session

/** The links of one session in a replay, by the number the recording gives them: the one the session is on, and those it left or that ended. */
internal class PlayedLinks {
    private val opened = LinkedHashMap<Int, ReplayLink>()

    /** Every credit the machines of the session passed to `keep`: each belongs to the link that was given it first. */
    val credits = ArrayList<Credit>()

    var held: Held = Held.Nothing
        private set

    fun open(
        number: LinkNumber,
        link: ReplayLink,
        now: Nanos,
    ) {
        opened[number.raw] = link
        held = Held.By(number, link)
        link.open(now)
    }

    /** The session is not on its link any more, whether that ended or not. */
    fun leave() {
        held = Held.Nothing
    }

    fun isHeld(number: LinkNumber): Boolean =
        when (val on = held) {
            Held.Nothing -> false
            is Held.By -> on.number == number
        }

    /** The link numbered [number] while its transport still runs it. */
    fun up(number: LinkNumber) = any(number)?.takeIf { it.isRun }

    /** The link numbered [number], over or not: what a holder lets go of comes back to it even after its end. */
    fun any(number: LinkNumber) = opened[number.raw]

    /** What gave the recorded [answer], as the replay numbers it: links in the order they opened. */
    fun asPlayed(answer: ReplayFact): Source {
        if (answer !is LinkFact) return Source.Session
        val at = opened.keys.indexOf(answer.link.raw)
        return if (at < 0) Source.NeverOpened(answer.link.raw) else Source.Link(at + 1)
    }

    fun dispose() {
        for (link in opened.values) link.dispose()
    }
}

/** Whether this fact is about the same link of the same session as [other]. */
internal fun <T> ReplayFact.isOf(other: T): Boolean where T : ReplayFact, T : LinkFact =
    this is LinkFact && at == other.at && link == other.link

/** Whether this is something the app did to its session, on whatever thread: no call of the lane, and no answer. */
internal fun ReplayFact.isTheApps(): Boolean =
    this is Reserved ||
        this is Submitted ||
        this is Abandoned ||
        this is QueuedCancelled ||
        this is Leaving ||
        this is StoreAnswered ||
        this is CloseAsked ||
        this is Released ||
        this is UploadSent ||
        this is UploadEnded ||
        this is UploadRefused ||
        this is MessageHandled

/** The place of the call this is about; none has the number this answers for any other fact. */
internal fun ReplayFact.place(): Long =
    when (this) {
        is Reserved -> seq
        is Submitted -> seq
        is Abandoned -> seq
        is QueuedCancelled -> seq
        is Leaving -> seq
        is UploadSent -> seq
        is UploadEnded -> seq
        is UploadRefused -> seq
        else -> -1L
    }
