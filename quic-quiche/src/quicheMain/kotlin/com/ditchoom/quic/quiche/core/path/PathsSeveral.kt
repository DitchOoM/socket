@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: what is kept beside a path is decided here.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.SingleOwner
import com.ditchoom.io.loop.Span
import com.ditchoom.quic.quiche.core.time.WakeSink
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket

/** Whether both ends hold several paths at once (RFC 10069): what the handshake agreed. */
internal enum class Agreed { OnePath, Several }

/** How quiche says one of the client's paths stands. */
internal enum class EndStanding {
    /** Proven, and not silent: it can carry at once. */
    Works,

    /** Proven, but two probe timeouts in a row passed there unanswered. */
    Silent,

    /** Not answered there yet. */
    Unproven,

    /** quiche holds no path there: never opened, or either end abandoned it. */
    Gone,
}

/** Whether a path stays open that another one took the place of, or that no move needs. */
internal enum class Stays { No, Open }

/** The path beside the one that carries, on the other network. */
@SingleOwner(owner = "path/PathsSeveral.kt")
internal sealed interface Spare {
    data object None : Spare

    /** [end]'s path is open and proven; [toward] says where a want has to lead for it to serve. */
    class Kept(
        val end: PathEnd,
        val toward: MoveWanted,
    ) : Spare
}

/** What the caller wants open before it is needed. */
internal sealed interface Ready {
    data object Nothing : Ready

    /** A path where [wanted] says, asked at [due]; one that fails is asked again [gap] later. */
    class Wanted(
        val wanted: MoveWanted,
        val due: Nanos,
        val gap: Span,
    ) : Ready
}

/** Whether the application waits for the path under test, having sent something since the last time this was asked. */
internal enum class Waited { No, Yes }

/** Whose socket was lost. */
internal enum class Lost { TheSpare, OfAMove }

/** What a client holds beside its path. */
internal sealed interface Several {
    /** Nothing: the connection has one path at a time, as RFC 9000 has it. */
    data object Off : Several

    class On(
        val paths: SeveralPaths,
    ) : Several
}

internal fun Several.keepsOneThatWorks(facts: PathFacts): Boolean =
    when (val now = kept()) {
        is Spare.None -> false
        is Spare.Kept -> facts.standing(now.end) == EndStanding.Works
    }

/** The spare, if it leads where [wanted] says and works: it is the caller's from here. Any other one is let go. */
internal fun Several.take(wanted: MoveWanted): Spare =
    when (this) {
        is Several.Off -> Spare.None
        is Several.On -> paths.take(wanted)
    }

/** The spare, if it works, for a connection whose carrying socket is gone: any path is better than none. */
internal fun Several.takeAny(): Spare =
    when (this) {
        is Several.Off -> Spare.None
        is Several.On -> paths.takeAny()
    }

/** What becomes of the path from [from] now that another, asked for [toward], carries: it is kept if it works and that one is on another network. */
internal fun Several.leaving(
    from: PathEnd,
    toward: MoveWanted,
): Promotion.Asked =
    when (this) {
        is Several.Off -> Promotion.Asked.Leaving
        is Several.On -> paths.leaving(from, toward)
    }

/** [landing] is over, its socket promoted: answers whether the path it left stays open. */
internal fun Several.landed(landing: Move.Landing): Stays =
    when (this) {
        is Several.Off -> Stays.No
        is Several.On -> paths.landed(landing)
    }

/** The path [probing] tested answered: whether it was only opened ahead, and stays beside the one that carries. */
internal fun Several.opened(probing: Move.Probing): Stays =
    when (this) {
        is Several.Off -> Stays.No
        is Several.On -> paths.opened(probing)
    }

/** The socket [ticket] is lost: the path of the spare is abandoned if it was that one's. */
internal fun Several.lost(ticket: SocketTicket): Lost =
    when (this) {
        is Several.Off -> Lost.OfAMove
        is Several.On -> paths.lost(ticket)
    }

/** From [now] on a path where [wanted] says is to be open before it is needed. */
internal fun Several.ready(
    now: Nanos,
    wanted: MoveWanted,
) = when (this) {
    is Several.Off -> Unit
    is Several.On -> paths.ready(now, wanted)
}

/** The network beside the platform's is given back: no path there is kept or opened. */
internal fun Several.unpinned() =
    when (this) {
        is Several.Off -> Unit
        is Several.On -> paths.unpinned()
    }

/** The spare, if the path from [on], which carried, is gone: the peer abandoned it. */
internal fun Several.heir(on: PathEnd): Spare =
    when (this) {
        is Several.Off -> Spare.None
        is Several.On -> paths.heir(on)
    }

/** At each serve: a spare that the peer abandoned is given up. Answers what is to be opened ahead at [now], each time once. */
internal fun Several.step(now: Nanos): Ready =
    when (this) {
        is Several.Off -> Ready.Nothing
        is Several.On -> paths.step(now)
    }

internal fun Several.offerWake(sink: WakeSink) =
    when (this) {
        is Several.Off -> Unit
        is Several.On -> paths.offerWake(sink)
    }

/** Whether quiche may write on another path than the one that carries. */
internal fun Several.apart(): Boolean =
    when (this) {
        is Several.Off -> false
        is Several.On -> paths.apart()
    }

/**
 * Whether the application, as [home] has it, waits for a path: the one beside the platform's carries and is silent. Then
 * the one under test on the platform's own route is asked as long as data is sent, as a connection of one path that stays there would find out.
 */
internal fun Several.waited(
    wanted: MoveWanted,
    home: PathHome,
): Waited =
    when (this) {
        is Several.Off -> Waited.No
        is Several.On -> paths.waited(wanted, home)
    }

internal fun Several.kept(): Spare =
    when (this) {
        is Several.Off -> Spare.None
        is Several.On -> paths.kept()
    }

/** The end of the spare, or [otherwise]. */
internal fun Several.endOr(otherwise: PathEnd): PathEnd =
    when (this) {
        is Several.Off -> otherwise
        is Several.On -> paths.endOr(otherwise)
    }

/**
 * What a client does with a second path both ends keep open. One path carries, and one more on another network stays open beside it: the one
 * a move left while it answered, or one opened ahead ([Ready]). A move that goes where it leads takes it, and asks nothing: quiche says
 * whether it works ([PathFacts.standing]). One left because it had stopped is not kept: it is opened anew when it is wanted, as a proof
 * from before the stop says nothing. A move that leads elsewhere lets it go first, so there are never more than two sockets that are written.
 * Made once the handshake agreed on several paths. Part of [ClientMachine], inside the connection only.
 */
@Confined
internal class SeveralPaths(
    private val facts: PathFacts,
    private val state: PathState,
    private val acts: PathActs,
    private val silence: PathSilence,
) {
    /** How the socket of the path that carries is pinned. */
    private var carriesOn: SocketPin = SocketPin.Default
    private var spare: Spare = Spare.None
    private var ready: Ready = Ready.Nothing
    private var handedSeen = 0L

    fun take(wanted: MoveWanted): Spare {
        val kept =
            when (val now = spare) {
                is Spare.None -> return now
                is Spare.Kept -> now
            }
        if (kept.leads(wanted) == Served.Already && facts.standing(kept.end) == EndStanding.Works) {
            spare = Spare.None
            return kept
        }
        letGo()
        return Spare.None
    }

    fun takeAny(): Spare =
        when (val now = spare) {
            is Spare.None -> now
            is Spare.Kept -> take(now.toward)
        }

    /** The spare is given up: its path is abandoned, its socket closed. */
    private fun letGo() {
        when (val was = spare) {
            is Spare.None -> Unit
            is Spare.Kept -> {
                spare = Spare.None
                acts.letGo(was.end)
            }
        }
    }

    fun leaving(
        from: PathEnd,
        toward: MoveWanted,
    ): Promotion.Asked {
        if (carriesOn.sameAs(toward.pin)) return Promotion.Asked.Leaving
        when (state.asker) {
            is Asker.Monitor -> Unit
            // It had stopped.
            is Asker.Rebind, is Asker.Early -> return Promotion.Asked.Leaving
        }
        when (state.socket) {
            is CarryingSocket.Open -> Unit
            is CarryingSocket.Gone -> return Promotion.Asked.Leaving
        }
        if (facts.standing(from) != EndStanding.Works) return Promotion.Asked.Leaving
        acts.said(PathCommand.Keep(from))
        return Promotion.Asked.Keeping
    }

    fun landed(landing: Move.Landing): Stays {
        val was = carriesOn
        carriesOn = landing.toward.pin
        return when (landing.promotion) {
            is Promotion.Asked.Keeping -> {
                spare = Spare.Kept(landing.from, landing.from.wantedAgain(was))
                Stays.Open
            }
            is Promotion.Asked.Leaving, is Promotion.Validating -> Stays.No
        }
    }

    fun opened(probing: Move.Probing): Stays {
        if (probing.toward.need != Need.Ahead) return Stays.No
        when (silence.now()) {
            is PathNews.Answering, is PathNews.Unheard -> Unit
            // It is needed now.
            is PathNews.Late, is PathNews.Silent -> return Stays.No
        }
        spare = Spare.Kept(probing.to, probing.toward.asNeeded())
        ready = ready.again()
        acts.keepBeside(probing.to)
        return Stays.Open
    }

    fun lost(ticket: SocketTicket): Lost =
        when (val was = spare) {
            is Spare.None -> Lost.OfAMove
            is Spare.Kept ->
                if (was.end.socket != ticket) {
                    Lost.OfAMove
                } else {
                    spare = Spare.None
                    acts.retire(was.end)
                    acts.leave(was.end)
                    Lost.TheSpare
                }
        }

    fun ready(
        now: Nanos,
        wanted: MoveWanted,
    ) {
        when (val was = ready) {
            is Ready.Wanted -> if (was.wanted.serves(wanted) == Served.Already) return
            is Ready.Nothing -> Unit
        }
        ready = Ready.Wanted(wanted, now, FIRST_GAP)
    }

    fun unpinned() {
        when (val was = ready) {
            is Ready.Nothing -> Unit
            is Ready.Wanted -> if (was.wanted.pin is SocketPin.Network) ready = Ready.Nothing
        }
        when (val now = spare) {
            is Spare.None -> Unit
            is Spare.Kept -> if (now.toward.pin is SocketPin.Network) letGo()
        }
    }

    fun heir(on: PathEnd): Spare = if (spare is Spare.Kept && facts.standing(on) == EndStanding.Gone) takeAny() else Spare.None

    fun step(now: Nanos): Ready {
        when (val was = spare) {
            is Spare.None -> Unit
            is Spare.Kept -> if (facts.standing(was.end) == EndStanding.Gone) letGo()
        }
        val wanted =
            when (val waits = waits()) {
                is Ready.Nothing -> return waits
                is Ready.Wanted -> waits
            }
        if (now < wanted.due) return Ready.Nothing
        ready = Ready.Wanted(wanted.wanted, now + wanted.gap.nanos, longer(wanted.gap))
        return wanted
    }

    /** What is to be opened ahead: nothing while a move is open, while there is a spare, or on the network that carries. */
    private fun waits(): Ready {
        val wanted =
            when (val now = ready) {
                is Ready.Nothing -> return now
                is Ready.Wanted -> now
            }
        val free = spare is Spare.None && state.moving() == Moving.Settled && state.socket is CarryingSocket.Open
        return if (free && !carriesOn.sameAs(wanted.wanted.pin)) wanted else Ready.Nothing
    }

    fun waited(
        wanted: MoveWanted,
        home: PathHome,
    ): Waited {
        val handed = home.dataHanded
        if (handed == handedSeen && home.writesWaiting == 0) return Waited.No
        handedSeen = handed
        val beside = carriesOn is SocketPin.Network && wanted.pin is SocketPin.Default
        return if (beside && silence.now() is PathNews.Silent) Waited.Yes else Waited.No
    }

    fun offerWake(sink: WakeSink) {
        when (val now = waits()) {
            is Ready.Nothing -> Unit
            is Ready.Wanted -> sink.offer(now.due)
        }
    }

    fun apart(): Boolean = spare is Spare.Kept

    fun kept(): Spare = spare

    fun endOr(otherwise: PathEnd): PathEnd =
        when (val now = spare) {
            is Spare.None -> otherwise
            is Spare.Kept -> now.end
        }

    private companion object {
        /** After a path opened ahead was not to be had: 1 s at first, doubled up to a minute. */
        val FIRST_GAP = Span(1_000_000_000L)
        const val LONGEST_GAP = 60_000_000_000L

        fun longer(gap: Span) = Span(minOf(gap.nanos * 2, LONGEST_GAP))

        /** This, its waits from the first one again: a path was opened. */
        fun Ready.again(): Ready =
            when (this) {
                is Ready.Nothing -> this
                is Ready.Wanted -> Ready.Wanted(wanted, due, FIRST_GAP)
            }

        /** Whether this leads where [wanted] says: over the same network beside the platform's, or from the same address on the platform's route. */
        fun Spare.Kept.leads(wanted: MoveWanted): Served =
            when {
                !toward.pin.sameAs(wanted.pin) -> Served.Not
                // The network was asked for, not an address there.
                wanted.pin is SocketPin.Network -> Served.Already
                // The same address on another network, or a fresh port: a socket of its own is what is asked for.
                wanted.asked == WantCause.Reopen -> Served.Not
                else -> end.key.carries(wanted)
            }

        /** This want of a path opened ahead, for the move that takes it: it is only opened no more. */
        fun MoveWanted.asNeeded(): MoveWanted = MoveWanted(bind, prior, network, named, pin)

        /** The want that leads back to this end, whose socket is pinned as [pin] says. */
        fun PathEnd.wantedAgain(pin: SocketPin): MoveWanted =
            when (pin) {
                is SocketPin.Default -> MoveWanted(key, prior)
                is SocketPin.Network -> MoveWanted(key, prior, pin.id, pin = pin)
            }
    }
}
