@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.readText
import com.ditchoom.outcome.Failure

/**
 * Overwrites known secrets, wherever they are in what the recording holds, with `x`s of the same length, in every [SecretForm].
 * The bytes a session read are searched as one stream for each of its links, so a secret cut in two arrivals (or
 * anywhere) is found; the parts of a call are searched as one; the text of a failure is searched too. Everything is copied
 * first: the recording scrubbed is never changed.
 */
internal class Scrubbing(
    private val memory: BufferFactory,
    private val secrets: Secrets,
    private val contents: ScrubContents,
) {
    private class Pattern(
        val bytes: PlatformBuffer,
        val secret: Int,
    )

    /** One link of one session: what a stream of bytes belongs to. */
    private data class OnLink(
        val session: Where.Session,
        val link: LinkNumber,
    )

    private val patterns = ArrayList<Pattern>(secrets.size * 4)
    private val matched = BooleanArray(secrets.size)
    private val failureTexts = ArrayList<Nanos>()
    private var overwritten = 0L

    fun run(
        facts: List<Recorded<Observed>>,
        handed: Handed,
        editing: Editing,
    ): Edited {
        val cloner = Cloner(memory, { it }, { _, q -> q })
        val out = ArrayList<Pair<Nanos, ReplayFact>>(facts.size)
        val runs = LinkedHashMap<OnLink, ArrayList<PlatformBuffer>>()
        val uploads = HashMap<String, ArrayList<PlatformBuffer>>()
        val draws = HashMap<String, ArrayList<PlatformBuffer>>()
        val sent = LinkedHashMap<OnLink, ArrayList<PlatformBuffer>>()
        try {
            buildPatterns()
            for (r in facts) {
                val f = r.fact as ReplayFact
                when (f) {
                    is Arrived -> {
                        val (copy, buffers) = cloner.arrived(f)
                        runs.getOrPut(OnLink(f.at, f.link)) { ArrayList() }.addAll(buffers)
                        out += r.at to copy
                    }
                    is Submitted -> {
                        val (copy, buffers) = cloner.submitted(f)
                        overwritten += scan(buffers)
                        overwritten += overwriteContents(f, buffers)
                        out += r.at to copy
                    }
                    is LayerEvent -> {
                        val (copy, buffers) = cloner.layerEvent(f)
                        overwritten += scan(buffers)
                        out += r.at to copy
                    }
                    is UploadSent -> {
                        val (copy, buffer) = cloner.uploadSent(f)
                        uploads.getOrPut("${f.at.name}#${f.seq}") { ArrayList() }.add(buffer)
                        out += r.at to copy
                    }
                    is RandomUsed -> {
                        val (copy, buffer) = cloner.randomUsed(f)
                        draws.getOrPut(f.at.name) { ArrayList() }.add(buffer)
                        out += r.at to copy
                    }
                    is BytesSent -> {
                        val (copy, buffers) = cloner.bytesSent(f)
                        sent.getOrPut(OnLink(f.at, f.link)) { ArrayList() }.addAll(buffers)
                        out += r.at to copy
                    }
                    is LinkEnded -> out += r.at to LinkEnded(f.at, f.link, f.now, failure(f.end, f.now))
                    is DialAnswered -> out += r.at to DialAnswered(f.at, f.now, failure(f.end, f.now))
                    else -> out += r.at to cloner.clone(f)
                }
            }
            for (run in runs.values) overwritten += scan(run)
            // The content a call uploaded is searched as one stream per call, and is all "contents": overwritten when asked.
            for (run in uploads.values) {
                overwritten += scan(run)
                if (contents is ScrubContents.Overwrite) overwritten += overwriteAll(run)
            }
            for (run in draws.values) overwritten += scan(run)
            // The bytes the machine wrote are searched and never changed: a secret in them is the machine's own (its settings),
            // and a file that says otherwise than the machine writes follows nothing.
            val sentFound = LinkedHashSet<Where.Session>()
            for ((on, run) in sent) if (find(run)) sentFound += on.session
            val forms = if (secrets.size == 0) emptyList() else SecretForm.All
            val unmatched = Secrets.ofTexts(secrets.texts.filterIndexed { i, _ -> !matched[i] })
            val findings = ScrubFindings(forms, unmatched, failureTexts, sentFound.toList())
            return editing.built(editing.build(out, handed, cloner.made), overwritten, findings)
        } catch (e: Throwable) {
            cloner.releaseAll()
            throw e
        } finally {
            for (p in patterns) p.bytes.freeNativeMemory()
        }
    }

    /** [end] with the secrets in its text overwritten; kept as it is when there are none. */
    private fun failure(
        end: Failure,
        at: Nanos,
    ): Failure {
        val text = FailureCodec.textOf(end)
        if (text.isEmpty() || patterns.isEmpty()) return end
        val buffer = memory.bytesOf(text)
        try {
            val changed = scan(listOf(buffer))
            if (changed == 0L) return end
            overwritten += changed
            if (FailureCodec.isOwnClass(end) && at !in failureTexts) failureTexts += at
            buffer.position(0)
            return FailureCodec.restated(end, buffer.readText(buffer.limit()))
        } finally {
            buffer.freeNativeMemory()
        }
    }

    private fun buildPatterns() {
        for ((i, text) in secrets.texts.withIndex()) {
            val seen = HashSet<String>()
            seen += text
            patterns += Pattern(memory.bytesOf(text), i)
            val source = memory.bytesOf(text)
            try {
                for (form in SecretForms.of(source)) {
                    if (form.length >= SecretForms.MIN_DERIVED &&
                        seen.add(form)
                    ) {
                        patterns += Pattern(memory.bytesOf(form), i)
                    }
                }
            } finally {
                source.freeNativeMemory()
            }
        }
    }

    /** Overwrites every place a secret is in [buffers] taken as one stream; answers how many bytes changed. */
    private fun scan(buffers: List<PlatformBuffer>): Long {
        if (patterns.isEmpty() || buffers.isEmpty()) return 0
        val chain = Chain(buffers)
        val hits = ArrayList<LongArray>()
        for (p in patterns) {
            val m = p.bytes.limit()
            if (m == 0) continue
            val first = p.bytes[0]
            var i = 0L
            while (i + m <= chain.size) {
                if (chain[i] == first && chain.matches(i, p.bytes, m)) {
                    hits += longArrayOf(i, i + m)
                    matched[p.secret] = true
                }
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

    /** Whether any secret is in [buffers] taken as one stream; nothing is changed. */
    private fun find(buffers: List<PlatformBuffer>): Boolean {
        if (patterns.isEmpty() || buffers.isEmpty()) return false
        val chain = Chain(buffers)
        var found = false
        for (p in patterns) {
            val m = p.bytes.limit()
            if (m == 0) continue
            val first = p.bytes[0]
            var i = 0L
            while (i + m <= chain.size) {
                if (chain[i] == first && chain.matches(i, p.bytes, m)) {
                    found = true
                    matched[p.secret] = true
                }
                i++
            }
        }
        return found
    }

    private fun overwriteAll(buffers: List<PlatformBuffer>): Long {
        var changed = 0L
        for (buffer in buffers) {
            for (j in 0 until buffer.limit()) {
                if (buffer[j] != X) {
                    buffer[j] = X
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
        val rule = contents
        if (rule !is ScrubContents.Overwrite) return 0
        if (original.call === CallParts.None) return 0
        val parts = rule.protocol.contentParts(original.call)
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
