package com.ditchoom.http

import com.ditchoom.sansio.FieldName
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Whether a client follows the redirects (RFC 9110 section 15.4) the server answers, and how far. Followed by default, up to
 * [Follow.DEFAULT_MAX_HOPS] hops; [Off] hands every 3xx answer to the caller. A client holds one, and a single request may carry another.
 */
@ExperimentalHttpApi
public sealed interface Redirects {
    /** A 3xx answer is the answer: nothing is followed. */
    public object Off : Redirects {
        override fun toString(): String = "Redirects.Off"
    }

    /** Follows up to [maxHops] redirects, then answers the last redirect as it is ([NotFollowed.LimitReached]). Make one with [of]; [Default] is 10. */
    public class Follow private constructor(
        public val maxHops: Int,
        /** The longest `Retry-After` (RFC 9110 section 10.2.3) of a redirect that is waited out; a longer one hands back the redirect. */
        public val retryAfterUpTo: Duration,
        /** The names, in lower case, of the fields that go along to another origin besides the harmless ones ([withFieldsAcrossOrigins]). */
        public val fieldsAcrossOrigins: Set<FieldName>,
    ) : Redirects {
        /** This policy waiting out a `Retry-After` of at most [bound] (negative counts as zero); zero never waits and hands the redirect back instead. */
        public fun withRetryAfterUpTo(bound: Duration): Follow = Follow(maxHops, bound.coerceAtLeast(Duration.ZERO), fieldsAcrossOrigins)

        /**
         * This policy sending the request's fields [names] to another origin too, instead of any named before. Without it a redirect that
         * leaves the origin (scheme, host or port) takes along only `Accept`, `Accept-Encoding`, `Accept-Language`, `User-Agent` and what describes
         * content that is sent again; every other field stays behind, because any may be a secret, and the observer is told ([RedirectFieldsWithheld]).
         * Whoever answers the redirect chooses that origin: name a credential only when every server you call may see it.
         */
        public fun withFieldsAcrossOrigins(names: Collection<FieldName>): Follow =
            Follow(maxHops, retryAfterUpTo, names.mapTo(LinkedHashSet()) { FieldName(it.text.lowercase()) })

        override fun equals(other: Any?): Boolean =
            other is Follow &&
                other.maxHops == maxHops &&
                other.retryAfterUpTo == retryAfterUpTo &&
                other.fieldsAcrossOrigins == fieldsAcrossOrigins

        override fun hashCode(): Int = 31 * (31 * maxHops + retryAfterUpTo.hashCode()) + fieldsAcrossOrigins.hashCode()

        override fun toString(): String =
            "Redirects.Follow($maxHops, retryAfterUpTo=$retryAfterUpTo, fieldsAcrossOrigins=$fieldsAcrossOrigins)"

        /** What [of] made: the policy, or the refusal of a limit outside 1..[MAX_HOPS_BOUND]. */
        public sealed interface Made {
            /** [follow] is the policy asked for. */
            public class Ok(
                public val follow: Follow,
            ) : Made

            /** The limit was outside 1..[MAX_HOPS_BOUND]; [given] is what was asked for. */
            public class OutOfRange(
                public val given: Int,
            ) : Made
        }

        public companion object {
            /** Ten hops, then the answer is a failure (browsers allow 20, Go 10, curl 30 when told to follow). */
            public const val DEFAULT_MAX_HOPS: Int = 10

            /** The most a client may be told to follow. */
            public const val MAX_HOPS_BOUND: Int = 50

            /** The policy following up to [maxHops] redirects, or [Made.OutOfRange]. */
            public fun of(maxHops: Int): Made =
                if (maxHops in
                    1..MAX_HOPS_BOUND
                ) {
                    Made.Ok(Follow(maxHops, DEFAULT_RETRY_AFTER_UP_TO, emptySet()))
                } else {
                    Made.OutOfRange(maxHops)
                }

            /** A `Retry-After` of up to five seconds is waited out. */
            public val DEFAULT_RETRY_AFTER_UP_TO: Duration = 5.seconds

            internal val Default: Follow = Follow(DEFAULT_MAX_HOPS, DEFAULT_RETRY_AFTER_UP_TO, emptySet())
        }
    }

    public companion object {
        /** [Follow] with its default limit. */
        public val Default: Redirects = Follow.Default
    }
}

/** The fragment of a URL reference (RFC 3986 section 3.5): it never goes on the wire, but a redirect inherits it (RFC 9110 section 10.2.2). */
@ExperimentalHttpApi
public sealed interface Fragment {
    /** The URL has none. */
    public object None : Fragment {
        override fun toString(): String = "Fragment.None"
    }

    /** `#text`: [text] is what follows the `#`, possibly empty. */
    public class Present(
        public val text: String,
    ) : Fragment {
        override fun equals(other: Any?): Boolean = other is Present && other.text == text

        override fun hashCode(): Int = text.hashCode()

        override fun toString(): String = "Fragment.Present(#$text)"
    }
}

/** One redirect that was followed: the server at [from] answered [status] and the request went on to [to] (with [fragment]). */
@ExperimentalHttpApi
public class Redirected(
    public val status: Status,
    public val from: Url,
    public val to: Url,
    public val fragment: Fragment,
) {
    // The origins alone: a path or a query may hold a token, and this is logged.
    override fun toString(): String = "Redirected($status ${from.origin} -> ${to.origin})"
}

/** Why the answer a caller got is a redirect (3xx) that was not followed. */
@ExperimentalHttpApi
public sealed interface NotFollowed {
    /** The request was made with [Redirects.Off]. */
    public object TurnedOff : NotFollowed {
        override fun toString(): String = "NotFollowed.TurnedOff"
    }

    /** 300 (a choice the caller makes), 304 (no new place) or a 3xx we do not know: not an automatic redirect. */
    public object NotAutomatic : NotFollowed {
        override fun toString(): String = "NotFollowed.NotAutomatic"
    }

    /** There is no `Location`, or more than one. */
    public object NoUsableLocation : NotFollowed {
        override fun toString(): String = "NotFollowed.NoUsableLocation"
    }

    /** `Location` is no http or https URL reference (another scheme, user information, a bad host, port or path). */
    public object LocationRefused : NotFollowed {
        override fun toString(): String = "NotFollowed.LocationRefused"
    }

    /** The redirect leaves https for http: credentials and content would cross in the clear. */
    public object ToCleartext : NotFollowed {
        override fun toString(): String = "NotFollowed.ToCleartext"
    }

    /** The redirect asks the caller to wait (`Retry-After`) longer than the policy's [Redirects.Follow.retryAfterUpTo]. */
    public object RetryAfterTooLong : NotFollowed {
        override fun toString(): String = "NotFollowed.RetryAfterTooLong"
    }

    /** Another redirect came after [limit] had been followed: the last redirect is the answer, and the chain holds the [limit] hops taken. */
    public class LimitReached(
        public val limit: Int,
    ) : NotFollowed {
        override fun toString(): String = "NotFollowed.LimitReached($limit)"
    }

    /** The redirect leads to a request already made on this call (same method and URL): following it would go round again. */
    public object Loop : NotFollowed {
        override fun toString(): String = "NotFollowed.Loop"
    }

    /** The request has content that cannot be sent again, and this redirect needs it sent again (307, 308, or a method that stays). */
    public object ContentNotRepeatable : NotFollowed {
        override fun toString(): String = "NotFollowed.ContentNotRepeatable"
    }
}

/**
 * The way a call went: every redirect followed ([hops], in order; empty when the first answer was the answer), and, when the
 * answer is itself a redirect, why it was not followed ([notFollowed]).
 */
@ExperimentalHttpApi
public sealed interface RedirectChain {
    /** The redirects followed, in order. */
    public val hops: List<Redirected>

    /** The first answer was the answer. */
    public object None : RedirectChain {
        override val hops: List<Redirected> get() = emptyList()

        override fun toString(): String = "RedirectChain.None"
    }

    /** [hops] were followed (possibly none) and the answer is a 3xx that stopped there, for [why]. */
    public class Stopped(
        override val hops: List<Redirected>,
        public val why: NotFollowed,
    ) : RedirectChain {
        override fun toString(): String = "RedirectChain.Stopped(${hops.size} hops, $why)"
    }

    /** [hops] were followed (at least one) and the last answer is not a redirect. */
    public class Followed(
        override val hops: List<Redirected>,
    ) : RedirectChain {
        override fun toString(): String = "RedirectChain.Followed(${hops.size} hops)"
    }
}
