package com.ditchoom.io

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * How many descriptors a load is given room for before it begins: a native library's extraction and load hold a few at once (the
 * resource's stream, the file written, the library opened, and what the JDK opens for its first temporary name).
 */
@InternalIoApi
const val LOAD_DESCRIPTORS: Int = 8

/**
 * Whether this process can hold [count] more descriptors right now: that many are opened at once on a file every host has, then
 * closed. Asked before work that must not begin with too few (a library load, the JDK's first use of a bean); throws nothing.
 * It opens files: only off a caller's thread, where every caller of it runs (a load, an [OpenPreparation]).
 */
@InternalIoApi
fun descriptorsAreFree(count: Int): Boolean {
    val held = ArrayList<RandomAccessFile>(count)
    return try {
        repeat(count) { held += RandomAccessFile(ALWAYS_THERE, "r") }
        true
    } catch (_: IOException) {
        false
    } finally {
        for (one in held) {
            try {
                one.close()
            } catch (_: IOException) {
                // closing a read-only descriptor: nothing to report
            }
        }
    }
}

/** `/dev/null` where the host has one (Linux, macOS, Android), else a file every JDK ships (Windows). */
private val ALWAYS_THERE: File =
    File("/dev/null").takeIf { it.exists() } ?: File(System.getProperty("java.home"), "release")

/**
 * The first socket a process opens initialises classes of the JDK that read files of its own, so that open begins only with
 * room for them: [hasRoom] answers whether it may. Once it answered yes it opens nothing more: one read of a reference.
 */
@InternalIoApi
object FirstOpen {
    private sealed interface State {
        data object NotYet : State

        data object Begun : State
    }

    private val state =
        java.util.concurrent.atomic
            .AtomicReference<State>(State.NotYet)

    /** Whether an open may begin: always once one has, else only while [LOAD_DESCRIPTORS] descriptors are free. Throws nothing. */
    fun hasRoom(on: OffCaller): Boolean {
        val now: State = state.get()
        if (now == State.Begun) return true
        if (!descriptorsAreFree(LOAD_DESCRIPTORS)) return false
        state.set(State.Begun)
        return true
    }
}
