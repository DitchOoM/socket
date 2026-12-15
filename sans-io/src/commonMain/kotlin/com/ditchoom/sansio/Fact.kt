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
    /** Hands each part of this fact to [out], in the order they read. */
    public abstract fun write(out: FactWriter)

    final override fun toString(): String {
        val line =
            StringBuilder()
                .append(level)
                .append(' ')
                .append(at)
                .append(' ')
                .append(this::class.simpleName ?: "Fact")
                .append('(')
        write(LineWriter(line))
        return line.append(')').toString()
    }
}

/**
 * Where a [Fact] puts its parts. A part with an empty name is printed without one. Nothing here takes a `String`: a
 * log line ([LineWriter] via `toString`), a file line or an export each implement these few verbs, and a fact is
 * unchanged.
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

    /** A thrown [value] by its type: its message can name anything. */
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
        value: Throwable,
    ) {
        label(name)
        line.append(value::class.simpleName ?: "Throwable")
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
