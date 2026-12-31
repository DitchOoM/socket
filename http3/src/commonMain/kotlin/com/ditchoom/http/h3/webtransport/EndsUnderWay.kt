@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.webtransport

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The streams of one session whose sending direction was asked to end, and whose end the peer may not have acknowledged yet: what a session
 * that ends in order waits for. A peer that is told of the session's end resets its streams (draft-17 section 6), so what is
 * still on its way then is lost.
 *
 * Any thread adds. The connection is asked now and then which of them the peer has whole, and those go: a session keeps those that are under
 * way and at most 32 more, or as many again, however many streams it has carried.
 */
internal class EndsUnderWay<S : Any>(
    /** Asks which of the streams the peer has whole, and tells them, once and on any thread. */
    private val askArrived: (List<S>, (Set<S>) -> Unit) -> Unit,
) {
    private val chain = AtomicReference<Chain<S>>(Chain.Empty)
    private val nextAsk = AtomicReference<NextAsk>(NextAsk.At(FEWEST_ASKED))

    private sealed interface Chain<out S> {
        val count: Int

        data object Empty : Chain<Nothing> {
            override val count: Int get() = 0
        }

        class One<S>(
            val stream: S,
            val before: Chain<S>,
        ) : Chain<S> {
            override val count: Int = before.count + 1
        }
    }

    /** When the connection is asked which streams the peer has whole. */
    private sealed interface NextAsk {
        /** Once this many are held. */
        class At(
            val count: Int,
        ) : NextAsk

        /** It has been asked, and has not answered. */
        data object UnderWay : NextAsk
    }

    /** [stream]'s end is on its way. */
    fun add(stream: S) {
        while (true) {
            val before = chain.load()
            val now = Chain.One(stream, before)
            if (!chain.compareAndSet(before, now)) continue
            when (val ask = nextAsk.load()) {
                is NextAsk.At -> if (now.count >= ask.count && nextAsk.compareAndSet(ask, NextAsk.UnderWay)) letArrivedGo()
                NextAsk.UnderWay -> Unit
            }
            return
        }
    }

    /** [gone] are the session's concern no more: they arrived, were cut, or go on after all. */
    fun remove(gone: Collection<S>) {
        if (gone.isEmpty()) return
        while (true) {
            val before = chain.load()
            var kept: Chain<S> = Chain.Empty
            before.forEach { if (it !in gone) kept = Chain.One(it, kept) }
            if (chain.compareAndSet(before, kept)) return
        }
    }

    /** The streams whose end is on its way now. */
    fun all(): List<S> = buildList { chain.load().forEach { add(it) } }

    private fun letArrivedGo() =
        askArrived(all()) { arrived ->
            remove(arrived)
            nextAsk.store(NextAsk.At(maxOf(FEWEST_ASKED, 2 * chain.load().count)))
        }

    private inline fun Chain<S>.forEach(each: (S) -> Unit) {
        var at = this
        while (at is Chain.One) {
            each(at.stream)
            at = at.before
        }
    }

    private companion object {
        /** So many streams are held before the connection is asked about them. */
        const val FEWEST_ASKED = 32
    }
}
