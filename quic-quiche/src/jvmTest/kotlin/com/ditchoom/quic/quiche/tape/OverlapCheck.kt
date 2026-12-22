package com.ditchoom.quic.quiche.tape

import com.ditchoom.quic.quiche.QuicheApi
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Checks that one thread is inside a connection at a time, on every call of the api it wraps: a call that finds another thread inside
 * the same connection (or config) is written, with both threads' names and the two calls, to the file `-Dquic.overlapCheck=<file>`
 * names, and counted. A summary line (calls checked, handles seen, overlaps) is appended when the JVM ends. Wrapping is done by a
 * local patch of the api loader that is never committed: the run that proved the claim is described in the design note.
 */
internal object OverlapCheck {
    private val file: File? = System.getProperty("quic.overlapCheck")?.let(::File)

    @JvmStatic
    fun enabled(): Boolean = file != null

    /** [api] with every call checked; the loader's patch calls it by name. */
    @JvmStatic
    @JvmName("wrap")
    fun wrap(api: QuicheApi): QuicheApi = OverlapCheckQuicheApi(api, Guard)

    private object Guard : OverlapGuard {
        private val inside = ConcurrentHashMap<Long, Held>()
        private val handles = ConcurrentHashMap.newKeySet<Long>()
        private val checked = AtomicLong()
        private val overlaps = AtomicLong()

        private class Held(
            val thread: Thread,
            val op: String,
        )

        init {
            Runtime.getRuntime().addShutdownHook(
                Thread {
                    val pid = ProcessHandle.current().pid()
                    val line = "SUMMARY pid=$pid calls=${checked.get()} handles=${handles.size} overlaps=${overlaps.get()}"
                    file?.appendText(line + "\n")
                    System.err.println("OVERLAPCHECK $line")
                },
            )
        }

        override fun enter(
            key: Long,
            op: String,
        ): Boolean {
            checked.incrementAndGet()
            handles.add(key)
            val me = Thread.currentThread()
            val prior = inside.putIfAbsent(key, Held(me, op)) ?: return true
            if (prior.thread === me) return false
            overlaps.incrementAndGet()
            val line = "OVERLAP handle=$key ${me.name} in $op while ${prior.thread.name} in ${prior.op}"
            file?.appendText(line + "\n")
            System.err.println("OVERLAPCHECK $line")
            return false
        }

        override fun leave(
            key: Long,
            owned: Boolean,
        ) {
            if (owned) inside.remove(key)
        }
    }
}
