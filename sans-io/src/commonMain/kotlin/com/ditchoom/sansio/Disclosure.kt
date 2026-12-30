package com.ditchoom.sansio

import kotlin.jvm.JvmInline

/** A piece of a fact that is safe to print as it stands: [Shown], a [Secret] (its word, or its text where everything is shown) or a [Sized] value. */
@ExperimentalSansIoApi
public sealed interface Part

/**
 * Text its author vouches carries no secret: a host, a path, a topic, a constant name. Writing a password as `Shown` is a
 * wrong word a review finds, not a forgotten one.
 */
@ExperimentalSansIoApi
@JvmInline
public value class Shown(
    public val text: String,
) : Part {
    override fun toString(): String = text
}

/**
 * Text that came from outside and can name anything: a peer's close reason, a platform's error string, an exception's
 * message. A [FactWriter] prints it as the fact's [Disclosure] decides: the text where everything is shown, `<12 B>`
 * elsewhere, so the text is never copied into a line that hides it.
 */
@ExperimentalSansIoApi
@JvmInline
public value class Foreign(
    public val text: String,
)

/** A value that is not shown, known only by its size in UTF-8 bytes: `<12 B>`. */
@ExperimentalSansIoApi
public class Sized internal constructor(
    public val bytes: Int,
) : Part {
    override fun equals(other: Any?): Boolean = other is Sized && other.bytes == bytes

    override fun hashCode(): Int = bytes

    override fun toString(): String = "<$bytes B>"
}

/**
 * A credential, cannot print itself: [toString] is always `<secret>`. Where secrets are hidden it is [Hidden] and holds
 * nothing, the text is never copied; where everything is shown ([Disclosure.Everything]) it is [Revealed], and only a
 * [FactWriter] prints the text.
 */
@ExperimentalSansIoApi
public sealed class Secret : Part {
    /** The word only; there is no text behind it. */
    public object Hidden : Secret()

    /** The text, kept because this fact was made where everything is shown. */
    public class Revealed internal constructor(
        public val text: Shown,
    ) : Secret() {
        override fun equals(other: Any?): Boolean = other is Revealed && other.text == text

        override fun hashCode(): Int = text.hashCode()
    }

    override fun toString(): String = "<secret>"
}

/** Marks what makes facts carry passwords, tokens and every query and header value in clear text (`withSecretsShown`). */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@kotlin.annotation.Target(AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.CLASS)
public annotation class ShowsSecrets

/**
 * What a fact made under it shows. Facts are made through it (`watch.tell { target(...) }`), so what is hidden never
 * reaches a fact: a hidden credential is the word [Secret.Hidden], a hidden query or header value is its size.
 *
 * [Production] is a real network's: credentials hidden, query and header values hidden unless named. [Everything] is a
 * simulation's and an opted-in run's.
 */
@ExperimentalSansIoApi
public sealed class Disclosure {
    /** What a fact made under this holds: one for each disclosure, shared by every such fact. */
    internal val under: Made.Under = Made.Under(this)

    /** [text] as a credential: [Secret.Hidden], or [Secret.Revealed] where everything is shown. */
    public abstract fun secret(text: String): Secret

    /** [text] as it is where everything is shown, its size elsewhere: what a [FactWriter] prints of a [Foreign]. */
    internal abstract fun appendForeign(
        out: StringBuilder,
        text: Foreign,
    )

    /** [fact] as a line under this disclosure, whatever it was made under. */
    public fun print(fact: Fact): String = fact.printedAs(this)

    /** The request target of [verb] ([Shown] `GET`, or empty) at [host] and [path], with its raw [query] string (without `?`). */
    public fun target(
        verb: Shown,
        host: Shown,
        path: Shown,
        query: String,
    ): Target = Target(verb, host, path, queryParts(query))

    /** The header [fields] (name, value) of a message. */
    public fun headers(fields: List<Pair<String, String>>): Headers =
        Headers(List(fields.size) { Field(Shown(fields[it].first), headerValue(fields[it].first, fields[it].second)) })

    internal abstract fun queryValue(
        name: String,
        value: String,
    ): Part

    internal abstract fun headerValue(
        name: String,
        value: String,
    ): Part

    private fun queryParts(query: String): List<Field> {
        if (query.isEmpty()) return emptyList()
        val pairs = query.split('&')
        return List(pairs.size) { i ->
            val eq = pairs[i].indexOf('=')
            if (eq <
                0
            ) {
                Field(Shown(pairs[i]), Shown(""))
            } else {
                Field(
                    Shown(pairs[i].substring(0, eq)),
                    queryValue(
                        pairs[i].substring(0, eq),
                        pairs[i].substring(
                            eq + 1,
                        ),
                    ),
                )
            }
        }
    }

    /**
     * A real network's: credentials are [Secret.Hidden]; a query value or a header value is its size unless its name is
     * in [shownQuery] / [shownHeaders] or (headers) in [SafeHeaders]. The defaults live in [Names].
     */
    public class Production internal constructor(
        private val shownQuery: Set<String>,
        private val shownHeaders: Set<String>,
    ) : Disclosure() {
        /** This, also showing the values of the query parameters [names]. */
        public fun showingQuery(vararg names: String): Production = Production(shownQuery + names.map { it.lowercase() }, shownHeaders)

        /** This, also showing the values of the header fields [names]. */
        public fun showingHeaders(vararg names: String): Production = Production(shownQuery, shownHeaders + names.map { it.lowercase() })

        override fun secret(text: String): Secret = Secret.Hidden

        override fun appendForeign(
            out: StringBuilder,
            text: Foreign,
        ) {
            out.append('<').append(utf8Size(text.text)).append(" B>")
        }

        override fun equals(other: Any?): Boolean =
            other is Production && other.shownQuery == shownQuery && other.shownHeaders == shownHeaders

        override fun hashCode(): Int = 31 * shownQuery.hashCode() + shownHeaders.hashCode()

        override fun toString(): String = "Disclosure.Production(query=$shownQuery, headers=$shownHeaders)"

        override fun queryValue(
            name: String,
            value: String,
        ): Part =
            when {
                Names.isCredential(name) -> Secret.Hidden
                name.lowercase() in shownQuery -> Shown(value)
                else -> Sized(utf8Size(value))
            }

        override fun headerValue(
            name: String,
            value: String,
        ): Part =
            when {
                Names.isCredential(name) -> Secret.Hidden
                name.lowercase() in shownHeaders || name.lowercase() in Names.SafeHeaders -> Shown(value)
                else -> Sized(utf8Size(value))
            }
    }

    /** A simulation's (`FakeNetwork`, `VirtualTransport`) and an opted-in run's: everything is shown. */
    public object Everything : Disclosure() {
        override fun secret(text: String): Secret = Secret.Revealed(Shown(text))

        override fun appendForeign(
            out: StringBuilder,
            text: Foreign,
        ) {
            out.append(text.text)
        }

        override fun toString(): String = "Disclosure.Everything"

        override fun queryValue(
            name: String,
            value: String,
        ): Part = if (Names.isCredential(name)) secret(value) else Shown(value)

        override fun headerValue(
            name: String,
            value: String,
        ): Part = if (Names.isCredential(name)) secret(value) else Shown(value)
    }

    public companion object {
        /** A real network's, showing no query or header value that is not in [Names.SafeHeaders]. */
        public val Default: Production get() = DefaultDisclosure.hidesAll
    }
}

/** Holds [Disclosure.Default]: made by [Disclosure]'s initialiser, its class and [Disclosure] would each initialise the other. */
@ExperimentalSansIoApi
private object DefaultDisclosure {
    val hidesAll: Disclosure.Production = Disclosure.Production(emptySet(), emptySet())
}

/** The one place that decides which names are credentials and which header values are safe to show. */
@ExperimentalSansIoApi
public object Names {
    /** Header fields whose values carry no secret. */
    public val SafeHeaders: Set<String> =
        setOf(
            "content-type",
            "content-length",
            "content-encoding",
            "content-language",
            "accept",
            "accept-encoding",
            "accept-language",
            "retry-after",
            "cache-control",
            "date",
            "server",
            "user-agent",
            "host",
            "connection",
            "transfer-encoding",
            "etag",
            "vary",
            "upgrade",
            "allow",
            "age",
            "expires",
            "last-modified",
            "te",
        )

    private val credentialWords: List<String> =
        listOf(
            "authorization",
            "cookie",
            "password",
            "passwd",
            "secret",
            "token",
            "apikey",
            "api-key",
            "api_key",
            "signature",
            "credential",
            "session",
        )

    /** Whether a query parameter or a header field named [name] carries a credential. */
    public fun isCredential(name: String): Boolean {
        val lower = name.lowercase()
        return credentialWords.any { lower.contains(it) } || lower == "x-amz-security-token" || lower == "sig" || lower == "key"
    }
}

internal fun utf8Size(text: String): Int {
    var size = 0
    var i = 0
    while (i < text.length) {
        val c = text[i]
        size +=
            when {
                c.code < 0x80 -> 1
                c.code < 0x800 -> 2
                c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate() -> {
                    i++
                    4
                }
                else -> 3
            }
        i++
    }
    return size
}
