package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.utf8Size

/**
 * What a conformance fixture says about where its peer's bytes came from, as the five header lines of a `v5` file between `began` and
 * `connections`: the case ([ConformanceCase]), the tool that produced the peer ([ConformanceTool]), the licence its bytes are shared
 * under ([Licence]), the layer whose peer plays it ([playsAt]) and the tool's own verdict when the bytes were captured
 * ([CaptureVerdict]). One file holds one case; a suite is a folder of them. Only a file labelled [RecordingLabel.Synthetic] has them,
 * and every such file has them.
 *
 * ```
 * case h2spec CaseId.H2Spec(H2SpecGroup.Http2, "8.1.2", 1)
 * tool h2spec v2.6.0 commit 70ac2294010887f48b18e2d64f5cccd48421fad1 sha256 157ee0de...
 * licence MIT notice third-party/h2spec/LICENSE
 * plays-at h2-frames
 * verdict-at-capture passed
 * ```
 */
@ExperimentalSansIoApi
public class Provenance(
    public val case: ConformanceCase,
    public val tool: ConformanceTool,
    public val licence: Licence,
    /** The layer whose peer plays the file (`h2-frames`): one short word, as [Protocol.name] is. */
    public val playsAt: String,
    public val verdict: CaptureVerdict,
) {
    init {
        word(playsAt, "plays-at")
    }

    internal fun lines(): String =
        "case ${case.suite} ${case.id}\n" +
            "tool ${tool.name} ${tool.version} commit ${tool.commit} sha256 ${tool.sha256}\n" +
            "licence ${licence.spdx} notice ${licence.notice}\n" +
            "plays-at $playsAt\n" +
            "verdict-at-capture ${verdict.word}\n"

    override fun equals(other: Any?): Boolean = other is Provenance && other.lines() == lines()

    override fun hashCode(): Int = lines().hashCode()

    override fun toString(): String =
        "Provenance(${case.suite} ${case.id}, ${tool.name} ${tool.version}, ${licence.spdx}, $playsAt, $verdict)"

    internal companion object {
        /** The five lines of a file, in the order [lines] writes them; a line that is not one of them is [Damage]. */
        fun read(lines: List<String>): Provenance {
            try {
                val c = lines[0].split(' ', limit = 3)
                if (c.size != 3 || c[0] != "case") throw Damage("the case line")
                val t = lines[1].split(' ')
                if (t.size != 7 || t[0] != "tool" || t[3] != "commit" || t[5] != "sha256") throw Damage("the tool line")
                val l = lines[2].split(' ')
                if (l.size != 4 || l[0] != "licence" || l[2] != "notice") throw Damage("the licence line")
                val p = lines[3].split(' ')
                if (p.size != 2 || p[0] != "plays-at") throw Damage("the plays-at line")
                val v = lines[4].split(' ')
                if (v.size != 2 || v[0] != "verdict-at-capture") throw Damage("the verdict line")
                val verdict =
                    when (v[1]) {
                        CaptureVerdict.Passed.word -> CaptureVerdict.Passed
                        CaptureVerdict.Failed.word -> CaptureVerdict.Failed
                        else -> throw Damage("the verdict of a capture")
                    }
                return Provenance(
                    ConformanceCase(c[1], c[2]),
                    ConformanceTool(t[1], t[2], t[4], t[6]),
                    Licence(l[1], l[3]),
                    p[1],
                    verdict,
                )
            } catch (e: ProvenanceInvalid) {
                throw Damage("a provenance line that is not valid: ${e.what}")
            }
        }
    }
}

/** A case of an outside suite: [suite] (`h2spec`) and its [id] as the suite's ledger prints it (`CaseId.H2Spec(...)`, [source][com.ditchoom.sansio.Provenance]). */
@ExperimentalSansIoApi
public class ConformanceCase(
    public val suite: String,
    public val id: String,
) {
    init {
        word(suite, "case suite")
        line(id, "case id")
    }

    override fun toString(): String = "ConformanceCase($suite $id)"
}

/** The pinned tool that produced the peer's bytes: its [name], [version] tag, source [commit] and the [sha256] of the binary it ran as (hex). */
@ExperimentalSansIoApi
public class ConformanceTool(
    public val name: String,
    public val version: String,
    public val commit: String,
    public val sha256: String,
) {
    init {
        word(name, "tool name")
        word(version, "tool version")
        hex(commit, "tool commit", 7, 64)
        hex(sha256, "tool sha256", 64, 64)
    }

    override fun toString(): String = "ConformanceTool($name $version)"
}

/** The licence the tool's bytes are shared under: its SPDX id and the path of the notice that ships with the fixture. */
@ExperimentalSansIoApi
public class Licence(
    public val spdx: String,
    public val notice: String,
) {
    init {
        word(spdx, "licence")
        word(notice, "licence notice")
    }

    override fun toString(): String = "Licence($spdx, $notice)"
}

/** What the tool itself said of the case when the bytes were captured: what the drift check compares with the ledger. */
@ExperimentalSansIoApi
public sealed class CaptureVerdict(
    internal val word: String,
) {
    public object Passed : CaptureVerdict("passed") {
        override fun toString(): String = "CaptureVerdict.Passed"
    }

    public object Failed : CaptureVerdict("failed") {
        override fun toString(): String = "CaptureVerdict.Failed"
    }
}

/** A part of a [Provenance] is empty, too long, holds a space or a control character where a word is meant, or is not hex: [what] says which. */
@ExperimentalSansIoApi
public class ProvenanceInvalid(
    public val what: String,
) : IllegalArgumentException() {
    override fun toString(): String = "ProvenanceInvalid($what)"
}

private const val MAX_WORD = 64
private const val MAX_ID = 180

private fun word(
    value: String,
    what: String,
) {
    if (value.isEmpty() || value.utf8Size() > MAX_WORD || value.any { it <= ' ' || it == '\u007f' }) {
        throw ProvenanceInvalid("$what of ${value.length} characters")
    }
}

private fun line(
    value: String,
    what: String,
) {
    if (value.isEmpty() || value.utf8Size() > MAX_ID || value.any { it < ' ' || it == '\u007f' }) {
        throw ProvenanceInvalid("$what of ${value.length} characters")
    }
}

private fun hex(
    value: String,
    what: String,
    min: Int,
    max: Int,
) {
    if (value.length !in min..max ||
        value.any { it !in '0'..'9' && it !in 'a'..'f' }
    ) {
        throw ProvenanceInvalid("$what of ${value.length} characters")
    }
}

/**
 * Which two ends a conformance capture was made between: the pinned tool and our own test server, both on this machine. Made only
 * by [loopback], which refuses an address that is not a loopback one, so a capture that touched a real network cannot be called
 * synthetic.
 */
@ExperimentalSansIoApi
public class ConformanceEnds private constructor(
    private val tool: String,
    private val ours: String,
) {
    override fun toString(): String = "ConformanceEnds($tool to $ours)"

    public companion object {
        /**
         * The tool's side and our server's side, each `host` or `host:port`: loopback only (`localhost`, `127.x.x.x`, `::1`).
         *
         * @throws RealNetworkRefused for any other address.
         */
        public fun loopback(
            tool: String,
            ours: String,
        ): ConformanceEnds {
            if (!isLoopback(tool)) throw RealNetworkRefused("tool")
            if (!isLoopback(ours)) throw RealNetworkRefused("server")
            return ConformanceEnds(tool, ours)
        }

        internal fun isLoopback(address: String): Boolean {
            val host =
                when {
                    address.startsWith("[") -> address.substringBefore(']').removePrefix("[")
                    address.count { it == ':' } == 1 -> address.substringBefore(':')
                    else -> address
                }
            if (host == "localhost" || host == "::1") return true
            val parts = host.split('.')
            if (parts.size != 4) return false
            val numbers = parts.map { p -> p.takeIf { it.length in 1..3 && it.all { c -> c in '0'..'9' } }?.toIntOrNull() ?: return false }
            return numbers.all { it in 0..255 } && numbers[0] == 127
        }
    }
}

/** A conformance capture was asked for with the [end] (`tool` or `server`) on an address that is not a loopback one: a real network is never recorded as synthetic. */
@ExperimentalSansIoApi
public class RealNetworkRefused(
    public val end: String,
) : IllegalArgumentException() {
    override fun toString(): String = "RealNetworkRefused(the $end end is not a loopback address)"
}

/** A [RecordingLabel.Synthetic] file was asked for in a way that is not allowed: [why]. */
@ExperimentalSansIoApi
public class SyntheticRefused(
    public val why: String,
) : IllegalStateException() {
    override fun toString(): String = "SyntheticRefused($why)"
}

/** What the scrubber searches a conformance capture for: the secrets of a real HTTP exchange. A capture between a tool and our own server has none. */
private val standardSecrets: Secrets =
    Secrets.of("Authorization:", "authorization:", "Proxy-Authorization:", "Cookie:", "cookie:", "Set-Cookie:", "set-cookie:", "Bearer ")

/**
 * The file of a conformance capture: a recording of a pinned outside tool against our own test server, written as one `v5` file
 * labelled [RecordingLabel.Synthetic], with [provenance]. The only way to write that label, and the three guards are here:
 * - [ends] can only be made of loopback addresses ([ConformanceEnds.loopback]), so a real network on either end is refused first;
 * - every connection says it went nowhere in particular ([Origin.Unknown]), and the file keeps no wall clock;
 * - the standard scrubber searches the capture (authorization, cookies, bearer tokens) and the file is refused if it finds anything.
 *
 * Unlike a recording of real bytes it may be written on CI.
 *
 * @throws SyntheticRefused when a connection names an address, or the scrubber found a secret.
 * @throws ConnectionMissing when a fact is of a session [connections] do not hold.
 */
@ExperimentalSansIoApi
public fun Recording<out Replayable>.recordConformance(
    memory: BufferFactory,
    connections: Connections,
    provenance: Provenance,
    @Suppress("UNUSED_PARAMETER") ends: ConformanceEnds,
): PlatformBuffer {
    for (i in 0 until connections.size) {
        if (connections[i].origin != Origin.Unknown) throw SyntheticRefused("connection ${connections[i].session.name} names an address")
    }
    val checked = edit(memory, RecordingEdit.Scrub(standardSecrets, ScrubContents.Keep))
    try {
        if (checked.overwritten.inWholeBytes != 0L || checked.scrub.sentSecret.isNotEmpty()) {
            throw SyntheticRefused("the scrubber found a secret in the capture of ${provenance.case.id}")
        }
    } finally {
        checked.release()
    }
    return RecordingWriter.real(this, memory, connections, Began.Unknown, RecordingLabel.Synthetic, ToolSource.Named(provenance))
}

/** Where a file's bytes came from: [Named] for a [RecordingLabel.Synthetic] file (its [Provenance]), [None] for every other one. */
public sealed interface ToolSource {
    /** The file says nothing of a tool: bytes of a real session, or a test's own. */
    public object None : ToolSource {
        override fun toString(): String = "None"
    }

    /** The five provenance lines of a conformance fixture. */
    public class Named(
        public val provenance: Provenance,
    ) : ToolSource {
        override fun equals(other: Any?): Boolean = other is Named && other.provenance == provenance

        override fun hashCode(): Int = provenance.hashCode()

        override fun toString(): String = "Named(${provenance.case.id})"
    }
}
