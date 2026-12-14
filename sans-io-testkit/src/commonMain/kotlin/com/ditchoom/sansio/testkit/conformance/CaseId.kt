package com.ditchoom.sansio.testkit.conformance

/**
 * What a conformance case stands for: an external suite's own case, named exactly as that suite names it, or one of our
 * own rule rows with no external twin. Typed, never a free string, so a ledger matches ids exactly and a typo is a
 * compile error. [source] is the id as Kotlin source: a failure prints it so it can be pasted into a replay.
 *
 * Open on purpose: a project that conformance-tests against a suite this kit does not know (a specification's numbered
 * statements, another tool's corpus) declares its own ids by implementing [CaseId], or [External] when an external
 * tool pins the list, in its own test code. Nothing in the kit matches over the ids exhaustively: a ledger and a replay
 * compare them by equality and print them by [source]. Implementations must be equal exactly when their [source] is, and
 * hash by it; [SourceId] does that.
 */
public interface CaseId {
    /** The suite the id belongs to (a ledger is per suite). */
    public val suite: String

    /** This id as a Kotlin expression. */
    public val source: String

    /**
     * An id an external tool reports: the ledger must account for every one of the pinned list, and no other
     * ([Ledger.check]).
     */
    public interface External : CaseId

    /** Autobahn|Testsuite case `section.sub.case`, e.g. 6.4.3 is `Autobahn(6, 4, 3)`. */
    public class Autobahn(
        public val section: Int,
        public val sub: Int,
        public val case: Int,
    ) : External {
        override val suite: String get() = "autobahn"
        override val source: String = "CaseId.Autobahn($section, $sub, $case)"

        override fun equals(other: Any?): Boolean = other is Autobahn && other.source == source

        override fun hashCode(): Int = source.hashCode()

        override fun toString(): String = source
    }

    /** An h3spec example, by its own description text, verbatim. */
    public class H3Spec(
        public val description: String,
    ) : External {
        override val suite: String get() = "h3spec"
        override val source: String = "CaseId.H3Spec(${quoted(description)})"

        override fun equals(other: Any?): Boolean = other is H3Spec && other.source == source

        override fun hashCode(): Int = source.hashCode()

        override fun toString(): String = source
    }

    /**
     * An h2spec case: its [group] (the tool's own: the server run's `generic`, `http2` and `hpack`, and the `h2spec client`
     * run), its section, and its 1-based number within the section, exactly as the tool prints `section/number`.
     */
    public class H2Spec(
        public val group: H2SpecGroup,
        public val section: String,
        public val number: Int,
    ) : External {
        override val suite: String get() = if (group == H2SpecGroup.Client) "h2spec-client" else "h2spec"
        override val source: String = "CaseId.H2Spec(H2SpecGroup.$group, ${quoted(section)}, $number)"

        override fun equals(other: Any?): Boolean = other is H2Spec && other.source == source

        override fun hashCode(): Int = source.hashCode()

        override fun toString(): String = source
    }

    /**
     * A case of llhttp's own test corpus (github.com/nodejs/llhttp, `test/request` and `test/response`): the markdown [file]
     * (`request/sample`) and the case's 1-based [number] within it.
     */
    public class Llhttp(
        public val file: String,
        public val number: Int,
    ) : External {
        override val suite: String get() = "llhttp"
        override val source: String = "CaseId.Llhttp(${quoted(file)}, $number)"

        override fun equals(other: Any?): Boolean = other is Llhttp && other.source == source

        override fun hashCode(): Int = source.hashCode()

        override fun toString(): String = source
    }

    /**
     * One story of a vendored HPACK encoder corpus (github.com/http2jp/hpack-test-case): the encoder's directory name and
     * the story's number (`story_NN.json`). A story is a sequence of header blocks decoded on one context.
     */
    public class HpackStory(
        public val encoder: String,
        public val story: Int,
    ) : External {
        override val suite: String get() = "hpack-test-case"
        override val source: String = "CaseId.HpackStory(${quoted(encoder)}, $story)"

        override fun equals(other: Any?): Boolean = other is HpackStory && other.source == source

        override fun hashCode(): Int = source.hashCode()

        override fun toString(): String = source
    }

    /**
     * One encoded file of the QPACK offline-interop corpus (github.com/qpackers/qifs, `encoded/`): the [draft] directory
     * (`qpack-06`, the corpus's name for the current wire format), the [encoder] directory (`ls-qpack`, `nghttp3`; `errors`
     * for the malformed inputs) and the [file] name (`netbsd.out.4096.100.1`: header lists, table size, blocked streams, ack mode).
     */
    public class Qif(
        public val draft: String,
        public val encoder: String,
        public val file: String,
    ) : External {
        override val suite: String get() = "qifs"
        override val source: String = "CaseId.Qif(${quoted(draft)}, ${quoted(encoder)}, ${quoted(file)})"

        override fun equals(other: Any?): Boolean = other is Qif && other.source == source

        override fun hashCode(): Int = source.hashCode()

        override fun toString(): String = source
    }

    /**
     * One alert of the IANA "TLS Alerts" registry (RFC 8446 section 6; registry `tls-parameters-6`): its [code] and registered [name] (`unknown_ca`, 48). Only assigned values are ids; reserved ones
     * are not alerts a stack may send.
     */
    public class TlsAlert(
        public val code: Int,
        public val name: String,
    ) : External {
        override val suite: String get() = "tls-alerts"
        override val source: String = "CaseId.TlsAlert($code, ${quoted(name)})"

        override fun equals(other: Any?): Boolean = other is TlsAlert && other.source == source

        override fun hashCode(): Int = source.hashCode()

        override fun toString(): String = source
    }

    /** A QUIC interop-runner test case (its name in `expectations.json`, e.g. `handshakeloss`) and a scenario number within it. */
    public class Interop(
        public val test: String,
        public val scenario: Int,
    ) : External {
        override val suite: String get() = "interop"
        override val source: String = "CaseId.Interop(${quoted(test)}, $scenario)"

        override fun equals(other: Any?): Boolean = other is Interop && other.source == source

        override fun hashCode(): Int = source.hashCode()

        override fun toString(): String = source
    }

    /**
     * A rule of an Internet-Draft that has no RFC number yet: the draft's [name] with its version
     * (`draft-ietf-webtrans-http3-17`), the [section] and the [rule] naming the row. No external twin, so never pinned.
     */
    public class Draft(
        public val name: String,
        public val section: String,
        public val rule: String,
    ) : CaseId {
        override val suite: String get() = name
        override val source: String = "CaseId.Draft(${quoted(name)}, ${quoted(section)}, ${quoted(rule)})"

        override fun equals(other: Any?): Boolean = other is Draft && other.source == source

        override fun hashCode(): Int = source.hashCode()

        override fun toString(): String = source
    }

    /** One of our own rows: RFC [rfc] section [section], and [rule] naming the row within it. No external twin, so never pinned. */
    public class Rfc(
        public val rfc: Int,
        public val section: String,
        public val rule: String,
    ) : CaseId {
        override val suite: String get() = "rfc$rfc"
        override val source: String = "CaseId.Rfc($rfc, ${quoted(section)}, ${quoted(rule)})"

        override fun equals(other: Any?): Boolean = other is Rfc && other.source == source

        override fun hashCode(): Int = source.hashCode()

        override fun toString(): String = source
    }
}

/**
 * A base for ids declared outside this kit: [suite] and [source] as given, equal to another [SourceId] of the same
 * class with the same [source], printed as [source]. [source] should be a Kotlin expression that rebuilds the id.
 */
public abstract class SourceId(
    override val suite: String,
    override val source: String,
) : CaseId {
    final override fun equals(other: Any?): Boolean = other != null && other::class == this::class && (other as SourceId).source == source

    final override fun hashCode(): Int = source.hashCode()

    final override fun toString(): String = source
}

/** Which h2spec run a case belongs to. */
public enum class H2SpecGroup { Generic, Http2, Hpack, Client }

private fun quoted(text: String): String {
    val out = StringBuilder("\"")
    for (c in text) {
        when (c) {
            '"', '\\', '$' -> out.append('\\').append(c)
            '\n' -> out.append("\\n")
            else -> out.append(c)
        }
    }
    return out.append('"').toString()
}
