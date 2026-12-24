package com.ditchoom.testkit.search

/** Where a test process runs, as far as the cost of a search (seeds, cases) is concerned. */
sealed interface SearchHost {
    /** A desktop or CI JVM, Kotlin/Native or JS process: the whole search is run here. */
    data object Desktop : SearchHost

    /** An Android emulator or device: the same code runs, a few times slower, under a lane that kills a run after 300 s without a test event. */
    data object Emulator : SearchHost
}

/** The host this test process runs on. */
internal expect fun searchHostOfThisRun(): SearchHost

/**
 * How many seeds, or cases, a search runs. A search of a model (a seeded simulation, a list of virtual hours) is the same common code on
 * every platform: the JVM runs all of it and finds what it finds, an emulator runs [onEmulator] of it, so that a lane of emulators is
 * not spent on a breadth that only the desktop run needs. At least one runs on the emulator, because there the point is the platform
 * under the code, not the width of the search.
 *
 * The one place a search is cut for a platform: a test names its two numbers here and never reads a platform itself.
 */
class SearchBreadth private constructor(
    val onDesktop: Int,
    val onEmulator: Int,
) {
    init {
        if (onEmulator !in 1..onDesktop) throw SearchBreadthRefused.EmulatorOutsideDesktop(onDesktop, onEmulator)
    }

    /** The count for [host]. */
    fun on(host: SearchHost): Int =
        when (host) {
            SearchHost.Desktop -> onDesktop
            SearchHost.Emulator -> onEmulator
        }

    /** The count for the host this process runs on. */
    val count: Int get() = on(searchHostOfThisRun())

    /** Seeds `1..count`, the first ones: a run on an emulator is a prefix of the run on the desktop, so a seed that fails there fails the same way here. */
    val seeds: LongRange get() = 1L..count.toLong()

    /** The first [count] of [all], in its order (the cases a test lists most telling first). */
    fun <T> of(all: List<T>): List<T> {
        if (all.size < onDesktop) throw SearchBreadthRefused.FewerCasesThanTheDesktopRuns(onDesktop, all.size)
        return all.take(count)
    }

    companion object {
        /** [onDesktop] on a desktop, [onEmulator] (at least one, at most [onDesktop]) on an emulator. */
        fun of(
            onDesktop: Int,
            onEmulator: Int,
        ): SearchBreadth = SearchBreadth(onDesktop, onEmulator)
    }
}

/** A search whose numbers do not fit each other, said by what they were. */
sealed class SearchBreadthRefused : IllegalArgumentException() {
    /** The emulator's count is none, or more than the desktop's. */
    class EmulatorOutsideDesktop(
        val onDesktop: Int,
        val onEmulator: Int,
    ) : SearchBreadthRefused()

    /** The list holds fewer cases than the desktop runs. */
    class FewerCasesThanTheDesktopRuns(
        val onDesktop: Int,
        val listed: Int,
    ) : SearchBreadthRefused()
}
