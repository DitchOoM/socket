package com.ditchoom.sansio

import com.ditchoom.buffer.ByteCount
import kotlin.time.Duration

/**
 * One thing an [Observer] is told. A fact does not write its own text: [toString] is final and goes through [write],
 * which hands every part to a [FactWriter] that accepts no plain `String`. A part is [Shown], a [Secret], a [Target],
 * [Headers], a number, a size or a time, so a new fact cannot print a value its author did not decide on.
 *
 * ```
 * class Kicked(override val at: Where, val by: Shown) : Fact(), ChatObserved {
 *     override val level get() = Level.Warning
 *     override fun write(out: FactWriter) = out.put("by", by)
 * }
 * ```
 */
@ExperimentalSansIoApi
public abstract class Fact : Observed {
    /**
     * What this fact prints as: the [Disclosure] it was made under, or, for a fact made on a loop's or lane's pass, that and
     * the pass number together. One field, so a fact made elsewhere is no larger for being able to say where it was made.
     */
    private var made: Made = Disclosure.Default.under

    final override val pass: Pass
        get() =
            when (val now = made) {
                is Made.OnAPass -> Pass.On(PassNumber(now.number))
                is Made.Under -> Pass.Elsewhere
            }

    /** Made on the pass numbered [number] of the loop or lane that made it. Set once, before anyone can see the fact. */
    @PublishedApi
    internal fun madeOnPass(number: Long) {
        made = Made.OnAPass(disclosure(), number)
    }

    private fun disclosure(): Disclosure =
        when (val now = made) {
            is Made.OnAPass -> now.disclosure
            is Made.Under -> now.disclosure
        }

    /** Hands each part of this fact to [out], in the order they read. */
    public abstract fun write(out: FactWriter)

    /**
     * Made where [by] decides what it shows: [toString] prints as [by] says from now on. Set once, by the watch that
     * offers the fact, before any observer can see it; a fact made anywhere else prints as [Disclosure.Default].
     */
    @PublishedApi
    internal fun disclosedBy(by: Disclosure) {
        made =
            when (val now = made) {
                is Made.OnAPass -> Made.OnAPass(by, now.number)
                is Made.Under -> by.under
            }
    }

    internal fun printedAs(by: Disclosure): String {
        val line =
            StringBuilder()
                .append(level)
                .append(' ')
                .append(at)
                .append(' ')
                .append(this::class.simpleName ?: "Fact")
                .append('(')
        write(LineWriter(line, by))
        line.append(')')
        val now = made
        if (now is Made.OnAPass) line.append(" pass ").append(now.number)
        return line.toString()
    }

    final override fun toString(): String = printedAs(disclosure())
}

/**
 * How a fact was made, in the one reference it holds: [Under] a disclosure (each disclosure holds the one it is, so a fact
 * made off a pass allocates nothing for it), or [OnAPass], which also says the pass.
 */
internal sealed class Made {
    class Under(
        val disclosure: Disclosure,
    ) : Made()

    class OnAPass(
        val disclosure: Disclosure,
        val number: Long,
    ) : Made()
}

/**
 * Where a [Fact] puts its parts. A part with an empty name is printed without one. Nothing here takes a `String`: a
 * log line ([LineWriter] via `toString`), a file line or an export each implement these few verbs, and a fact is
 * unchanged.
 *
 * An app implements this interface (an export to its own log or file format), so it is open to implementers with no opt-in; a member added later has a default body.
 */
@ExperimentalSansIoApi
public interface FactWriter {
    public fun put(
        name: String,
        value: Shown,
    )

    /** [value] as it is: the word `<secret>`, or the text where everything is shown. */
    public fun put(
        name: String,
        value: Secret,
    )

    public fun put(
        name: String,
        value: Sized,
    )

    public fun put(
        name: String,
        value: Long,
    )

    public fun put(
        name: String,
        value: ByteCount,
    )

    public fun put(
        name: String,
        value: Duration,
    )

    /** [value] as one subject, `GET host/path?name=value`; the line prints it without [name]. */
    public fun put(
        name: String,
        value: Target,
    )

    /** Each field as `name=value`; [name] is not printed. */
    public fun put(
        name: String,
        value: Headers,
    )

    /**
     * [value] as the line decides: its text where everything is shown, its size where it is not. For text that came from
     * outside and can name anything: a peer's close reason, a platform's error string.
     */
    public fun put(
        name: String,
        value: Foreign,
    )

    /**
     * A thrown [value]: its type, and the chain of its causes by type. Where everything is shown each also has its message;
     * elsewhere each message is its size, `IllegalStateException(<34 B>)`. A [Described] one also puts its own typed parts.
     */
    public fun put(
        name: String,
        value: Throwable,
    )

    /** Opens a group named [name] of [kind]: what is put until [end] belongs to it. */
    public fun begin(
        name: String,
        kind: Shown,
    )

    /** Closes the group the last [begin] opened. */
    public fun end()

    public fun put(
        name: String,
        value: Int,
    ): Unit = put(name, value.toLong())
}

/** [body] put in a group named [name] of [kind]. */
@ExperimentalSansIoApi
public inline fun FactWriter.group(
    name: String,
    kind: Shown,
    body: FactWriter.() -> Unit,
) {
    begin(name, kind)
    body()
    end()
}

/** The one-line form of a fact: `name=value, name=value`. */
internal class LineWriter(
    private val line: StringBuilder,
    private val disclosure: Disclosure,
) : FactWriter {
    private fun label(name: String) {
        if (line.last() != '(') line.append(", ")
        if (name.isNotEmpty()) line.append(name).append('=')
    }

    override fun put(
        name: String,
        value: Shown,
    ) {
        label(name)
        line.append(value.text)
    }

    override fun put(
        name: String,
        value: Secret,
    ) {
        label(name)
        when (value) {
            is Secret.Hidden -> line.append(value)
            is Secret.Revealed -> line.append(value.text.text)
        }
    }

    override fun put(
        name: String,
        value: Sized,
    ) {
        label(name)
        line.append(value)
    }

    override fun put(
        name: String,
        value: Long,
    ) {
        label(name)
        line.append(value)
    }

    override fun put(
        name: String,
        value: ByteCount,
    ) {
        label(name)
        line.append(value.inWholeBytes).append(" B")
    }

    override fun put(
        name: String,
        value: Duration,
    ) {
        label(name)
        line.append(value)
    }

    override fun put(
        name: String,
        value: Target,
    ) {
        if (line.last() != '(') line.append(", ")
        value.appendTo(line)
    }

    override fun put(
        name: String,
        value: Headers,
    ) {
        if (value.fields.isEmpty()) return
        if (line.last() != '(') line.append(", ")
        value.appendTo(line)
    }

    override fun put(
        name: String,
        value: Foreign,
    ) {
        label(name)
        disclosure.appendForeign(line, value)
    }

    override fun put(
        name: String,
        value: Throwable,
    ) {
        label(name)
        appendThrown(line, value, disclosure)
    }

    override fun begin(
        name: String,
        kind: Shown,
    ) {
        label(name)
        line.append(kind.text).append('(')
    }

    override fun end() {
        line.append(')')
    }
}

private fun StringBuilder.appendPart(part: Part) {
    when (part) {
        is Shown -> append(part.text)
        is Sized -> append(part)
        is Secret.Hidden -> append(part)
        is Secret.Revealed -> append(part.text.text)
    }
}

internal fun Target.appendTo(out: StringBuilder) {
    if (verb.text.isNotEmpty()) out.append(verb.text).append(' ')
    out.append(host.text).append(path.text)
    for (i in query.indices) {
        out.append(if (i == 0) '?' else '&').append(query[i].name.text).append('=')
        out.appendPart(query[i].value)
    }
}

internal fun Headers.appendTo(out: StringBuilder) {
    for (i in fields.indices) {
        if (i > 0) out.append(", ")
        out.append(fields[i].name.text).append('=')
        out.appendPart(fields[i].value)
    }
}
