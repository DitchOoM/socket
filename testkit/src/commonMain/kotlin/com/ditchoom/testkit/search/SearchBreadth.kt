package com.ditchoom.testkit.search

/** Where a test process runs, as far as the cost of a search (seeds, cases) is concerned. */
sealed interface SearchHost {
    /** A desktop or CI JVM or JS process: the whole search is run here. */
    data object Desktop : SearchHost

    /** An Android emulator or device: the same code runs, a few times slower, under a lane that kills a run after 300 s without a test event. */
    data object Emulator : SearchHost

    /** A Kotlin/Native test binary: built without optimisation, it runs the same code some twenty times slower than a warm JVM. */
    data object NativeDebug : SearchHost
}

/** The host this test process runs on. */
internal expect fun searchHostOfThisRun(): SearchHost

/**
 * How many seeds, or cases, a search runs. A search of a model (a seeded simulation, a list of virtual hours) is the same common code on
 * every platform: the JVM runs all of it and finds what it finds, an emulator or a native test binary runs [onSlowHost] of it, so that their
 * lanes are not spent on a breadth that only the JVM's run needs. At least one runs there, because there the point is the platform under
 * the code, not the width of the search.
 *
 * The one place a search is cut for a platform: a test names its two numbers here and never reads a platform itself.
 */
class SearchBreadth private constructor(
    val onDesktop: Int,
    val onSlowHost: Int,
) {
    init {
        if (onSlowHost !in 1..onDesktop) throw SearchBreadthRefused.SlowHostOutsideDesktop(onDesktop, onSlowHost)
    }

    /** The count for [host]. */
    fun on(host: SearchHost): Int =
        when (host) {
            SearchHost.Desktop -> onDesktop
            SearchHost.Emulator, SearchHost.NativeDebug -> onSlowHost
        }

    /** The count for the host this process runs on. */
    val count: Int get() = on(searchHostOfThisRun())

    /** Seeds `1..count`, the first ones: a run on a slow host is a prefix of the run on the desktop, so a seed that fails there fails the same way here. */
    val seeds: LongRange get() = 1L..count.toLong()

    /** The first [count] of [all], in its order (the cases a test lists most telling first). */
    fun <T> of(all: List<T>): List<T> {
        if (all.size < onDesktop) throw SearchBreadthRefused.FewerCasesThanTheDesktopRuns(onDesktop, all.size)
        return all.take(count)
    }

    companion object {
        /** [onDesktop] on a desktop, [onSlowHost] (at least one, at most [onDesktop]) on a slow host. */
        fun of(
            onDesktop: Int,
            onSlowHost: Int,
        ): SearchBreadth = SearchBreadth(onDesktop, onSlowHost)
    }
}

/** A search whose numbers do not fit each other, said by what they were. */
sealed class SearchBreadthRefused : IllegalArgumentException() {
    /** The slow host's count is none, or more than the desktop's. */
    class SlowHostOutsideDesktop(
        val onDesktop: Int,
        val onSlowHost: Int,
    ) : SearchBreadthRefused()

    /** The list holds fewer cases than the desktop runs. */
    class FewerCasesThanTheDesktopRuns(
        val onDesktop: Int,
        val listed: Int,
    ) : SearchBreadthRefused()
}
