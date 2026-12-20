@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.Value

/**
 * [content] with the secrets overwritten: a copy of it, of the same length, and how many of its bytes were changed. Give the copy
 * back with `freeNativeMemory()`.
 */
@ExperimentalSansIoApi
@Value
public class Overwritten internal constructor(
    public val content: PlatformBuffer,
    public val changed: Int,
)

/**
 * A copy of [content] (from its position to its limit, which are not moved) where every place one of these secrets is, in every
 * [SecretForm], is overwritten with `x` of the same length. The same search a scrub of a recording makes, for content a protocol's
 * own reader has already decoded (a header value, a body): nothing is found that a scrub could not find, and the same is not found
 * (a hash, a compression, an encryption, a secret nobody named).
 */
@ExperimentalSansIoApi
public fun Secrets.overwriteIn(
    content: ReadBuffer,
    memory: BufferFactory = BufferFactory.managed(),
): Overwritten {
    val size = content.remaining()
    val copy = memory.allocate(maxOf(1, size).bytes)
    copy.write(content.slice())
    copy.resetForRead()
    val patterns = ArrayList<PlatformBuffer>()
    try {
        for (text in texts) {
            val seen = HashSet<String>()
            seen += text
            patterns += memory.bytesOf(text)
            val source = memory.bytesOf(text)
            try {
                for (form in SecretForms.of(source)) {
                    if (form.length >= SecretForms.MIN_DERIVED && seen.add(form)) patterns += memory.bytesOf(form)
                }
            } finally {
                source.freeNativeMemory()
            }
        }
        // Every hit is found in the content as it was, and then overwritten, so a form inside another is not missed.
        val hits = ArrayList<IntArray>()
        for (p in patterns) {
            val m = p.limit()
            if (m == 0) continue
            val first = p[0]
            var i = 0
            while (i + m <= size) {
                if (copy[i] == first && matches(copy, i, p, m)) hits += intArrayOf(i, i + m)
                i++
            }
        }
        var changed = 0
        for (h in hits) {
            for (j in h[0] until h[1]) {
                if (copy[j] != X) {
                    copy[j] = X
                    changed++
                }
            }
        }
        return Overwritten(copy, changed)
    } finally {
        for (p in patterns) p.freeNativeMemory()
    }
}

private fun matches(
    haystack: PlatformBuffer,
    at: Int,
    pattern: PlatformBuffer,
    length: Int,
): Boolean {
    for (k in 1 until length) if (haystack[at + k] != pattern[k]) return false
    return true
}

private const val X: Byte = 0x78
