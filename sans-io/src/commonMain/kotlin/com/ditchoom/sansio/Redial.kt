package com.ditchoom.sansio

import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference

/**
 * What a transport tells a session that waits to dial again: the network is worth a try now ([dialNow]), or there is none
 * ([offline]). A hint, never a fact: the session still tries at its slowest pace while offline, because whoever says so
 * can be wrong. One per session; a transport gets it in [Transport.idle], from any thread, and nothing is queued: the last
 * word stands. Pure state with no clock: the session reads it on its own clock, so tests run it in virtual time.
 */
@ExperimentalSansIoApi
public class Redial internal constructor() {
    private val heard = AtomicReference<Heard>(Heard.Nothing)
    private val asked = AtomicReference<Ask>(Ask.None)

    @Volatile
    private var sleeper: LaneWake = Deaf

    /** The transport's own, kept from one [Transport.idle] of this session to its next; the session never reads it. */
    public var note: Any = Unit

    /**
     * The network can route off its link again: dial now, paced by the session, and count ends in a row afresh. After a server that was
     * not trusted the count goes on, and the pace is slower: the same network has the same login page.
     */
    public fun dialNow() {
        // The word of another network, not read yet, says more.
        while (true) {
            val now = heard.load()
            if (now === Heard.AnotherNetwork || heard.compareAndSet(now, Heard.DialNow)) break
        }
        ring()
    }

    /** The network is another one than at the last dial: dial now, paced by the session, and count ends in a row afresh, whatever they were. */
    @InternalSansIoApi
    public fun anotherNetwork() {
        heard.store(Heard.AnotherNetwork)
        ring()
    }

    /** There is no network: keep the timer, but spend no dial budget and try only as slowly as the session's offline pace. */
    public fun offline() {
        // Said again, it changes nothing and wakes nobody: a transport may repeat what its monitor reports.
        if (heard.exchange(Heard.Offline) !== Heard.Offline) ring()
    }

    /**
     * For the transport's [Transport.idle]: [wake] runs once something rang (a hint, or the session closing). Answers
     * false when it rang before, so there is nothing to wait for. Call [disarm] when idle returns.
     */
    public fun arm(wake: LaneWake): Boolean {
        sleeper = wake
        return bell === Bell.Still
    }

    /** Forgets the [arm]ed wake. */
    public fun disarm() {
        sleeper = Deaf
    }

    @Volatile
    private var bell: Bell = Bell.Still

    internal fun ring() {
        bell = Bell.Rang
        sleeper.wake()
    }

    /** The session is about to sleep: forget the ring, so only what comes after wakes it. Read what was heard after this. */
    internal fun rest() {
        bell = Bell.Still
    }

    internal fun listen(): Heard = heard.load()

    /** Takes the pending [hint]; what was heard since is kept. */
    internal fun take(hint: Heard.Hint) {
        heard.compareAndSet(hint, Heard.Nothing).let { }
    }

    /** The app asks for a dial ([Session.dialNow]). Kept apart from what the network says, which does not take it back. Any thread. */
    internal fun ask() {
        asked.store(Ask.Now)
        ring()
    }

    /** Whether the app asked since the last look. */
    internal fun takeAsk(): Boolean = asked.exchange(Ask.None) === Ask.Now

    /** A dial begins: what was heard about the last wait is spent, and the app has the dial it asked for. */
    internal fun spent() {
        heard.store(Heard.Nothing)
        asked.store(Ask.None)
    }

    internal sealed interface Heard {
        object Nothing : Heard

        /** What says that a dial may work now. */
        sealed interface Hint : Heard

        object DialNow : Hint

        object AnotherNetwork : Hint

        object Offline : Heard
    }

    private sealed interface Ask {
        object None : Ask

        object Now : Ask
    }

    /** Whether something rang since the session last lay down to sleep. */
    private sealed interface Bell {
        object Still : Bell

        object Rang : Bell
    }

    private object Deaf : LaneWake {
        override fun wake() = Unit
    }
}
