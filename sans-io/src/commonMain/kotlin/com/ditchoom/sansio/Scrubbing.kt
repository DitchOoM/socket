@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer

/**
 * Overwrites known secrets, wherever they are in what the recording holds, with `x`s of the same length. The bytes a session
 * read are searched as one stream from the link's opening to its end, so a secret cut in two arrivals is found; the parts of a
 * call are searched as one. Everything is copied first: the recording scrubbed is never changed.
 */
internal class Scrubbing(
    private val memory: BufferFactory,
    private val secrets: Secrets,
    private val contents: ScrubContents,
) {
    private val patterns = ArrayList<PlatformBuffer>(secrets.size)
    private var overwritten = 0L

    fun run(
        facts: List<Recorded<Observed>>,
        handed: Handed,
        editing: Editing,
    ): Edited {
        val cloner = Cloner(memory, { it }, { _, q -> q })
        val out = ArrayList<Pair<Nanos, ReplayFact>>(facts.size)
        val runs = HashMap<String, ArrayList<PlatformBuffer>>()
        try {
            for (text in secrets.texts) patterns += memory.bytesOf(text)
            for (r in facts) {
                val f = r.fact as ReplayFact
                when (f) {
                    is LinkOpened -> {
                        runs.remove(f.at.name)?.let { overwritten += scan(it) }
                        out += r.at to cloner.clone(f)
                    }
                    is Arrived -> {
                        val (copy, buffer) = cloner.arrived(f)
                        if (buffer != null) runs.getOrPut(f.at.name) { ArrayList() }.add(buffer)
                        out += r.at to copy
                    }
                    is Submitted -> {
                        val (copy, buffers) = cloner.submitted(f)
                        overwritten += scan(buffers)
                        overwritten += overwriteContents(f, buffers)
                        out += r.at to copy
                    }
                    else -> out += r.at to cloner.clone(f)
                }
            }
            for (run in runs.values) overwritten += scan(run)
            return editing.built(editing.build(out, handed, cloner.made), overwritten)
        } catch (e: Throwable) {
            cloner.releaseAll()
            throw e
        } finally {
            for (p in patterns) p.freeNativeMemory()
        }
    }

    /** Overwrites every place a secret is in [buffers] taken as one stream; answers how many bytes changed. */
    private fun scan(buffers: List<PlatformBuffer>): Long {
        if (patterns.isEmpty() || buffers.isEmpty()) return 0
        val chain = Chain(buffers)
        val hits = ArrayList<LongArray>()
        for (p in patterns) {
            val m = p.limit()
            if (m == 0) continue
            val first = p[0]
            var i = 0L
            while (i + m <= chain.size) {
                if (chain[i] == first && chain.matches(i, p, m)) hits += longArrayOf(i, i + m)
                i++
            }
        }
        var changed = 0L
        for (h in hits) {
            for (j in h[0] until h[1]) {
                if (chain[j] != X) {
                    chain[j] = X
                    changed++
                }
            }
        }
        return changed
    }

    private fun overwriteContents(
        original: Submitted,
        buffers: List<PlatformBuffer>,
    ): Long {
        val rule = contents as? ScrubContents.Overwrite ?: return 0
        if (original.call === CallParts.None) return 0
        val parts = rule.player.contentParts(RecordedCall(original.at, Seq(original.seq), original.call))
        var changed = 0L
        for (i in parts) {
            val buffer = buffers.getOrNull(i) ?: continue
            for (j in 0 until buffer.limit()) {
                if (buffer[j] != X) {
                    buffer[j] = X
                    changed++
                }
            }
        }
        return changed
    }

    private companion object {
        const val X: Byte = 0x78
    }
}

/** Several buffers read as one run of bytes, each from 0 to its limit. */
private class Chain(
    private val parts: List<PlatformBuffer>,
) {
    private val starts = LongArray(parts.size + 1)

    init {
        for (i in parts.indices) starts[i + 1] = starts[i] + parts[i].limit()
    }

    val size: Long get() = starts[parts.size]

    private fun part(index: Long): Int {
        var lo = 0
        var hi = parts.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (starts[mid] <= index) lo = mid else hi = mid - 1
        }
        return lo
    }

    operator fun get(index: Long): Byte {
        val k = part(index)
        return parts[k][(index - starts[k]).toInt()]
    }

    operator fun set(
        index: Long,
        value: Byte,
    ) {
        val k = part(index)
        parts[k][(index - starts[k]).toInt()] = value
    }

    fun matches(
        at: Long,
        pattern: PlatformBuffer,
        length: Int,
    ): Boolean {
        for (j in 1 until length) if (this[at + j] != pattern[j]) return false
        return true
    }
}
