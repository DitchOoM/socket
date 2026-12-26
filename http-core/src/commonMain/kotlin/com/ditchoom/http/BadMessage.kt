package com.ditchoom.http

import com.ditchoom.outcome.End

/**
 * A message the peer sent that breaks a rule of HTTP, named by what was wrong with it and the same for HTTP/1.1, HTTP/2 and
 * HTTP/3. The rules of each version (`H1Violation`, `H2Violation`, `Http3Violation`) keep their own types,
 * codes and places in their specification; the ones whose mistake every version can make ALSO carry one of the kinds below, so
 * a caller that only wants to say "the host was wrong" or "the length was wrong" writes one `is` for all three:
 *
 * ```text
 * when (val why = ended) {
 *     is BadMessage.Length -> answer(400, "the length of the content is wrong")
 *     is BadMessage.Header -> answer(400, "a field is not allowed")
 *     is BadMessage -> answer(400, "the message is malformed")
 *     else -> ...
 * }
 * ```
 *
 * The kinds are [Host], [Header], [Length] and [Status]. Four, because a fifth would need a mistake that every version makes in
 * the same way: frames in the wrong order (HTTP/2 and HTTP/3), pseudo-fields in the wrong order (HTTP/2 and HTTP/3) and a
 * response nobody asked for (HTTP/1.1) have no such shared meaning, so they stay with their version.
 *
 * Not sealed: the versions are in three modules and a sealed type must be in one. A `when` over the kinds therefore needs an `else`,
 * and a new kind can be added without breaking one that has it. Nobody outside the HTTP modules implements them (opt-in
 * [InternalHttpApi]): a rule that is a kind is one of ours.
 *
 * A rule is exactly one kind, and is still its version's own type as well (`H1Violation.Host.DuplicateHost` is a
 * `H1Violation.Host` and a `BadMessage.Host`). In a `when` that names both parents, the FIRST match wins: put the one you mean to
 * handle first.
 *
 * Where a version has one rule for what another splits (HTTP/2 reports every field mistake of a message as `MalformedFields`), it is the kind that rule
 * covers most: [Header]. The host is the exception, with its own HTTP/2 rule (`MalformedHost`), so that the same host mistake is [Host] in all three versions.
 */
@ExperimentalHttpApi
@SubclassOptInRequired(InternalHttpApi::class)
public interface BadMessage : End.Violated {
    /** The host the request names is missing, given twice, or not the one its `:authority` or request line names (RFC 9110 section 7.2). */
    @SubclassOptInRequired(InternalHttpApi::class)
    public interface Host : BadMessage

    /** A field of the message is not allowed: its name, its value, a field that belongs to the connection, a pseudo-field that is missing, repeated or misplaced. */
    @SubclassOptInRequired(InternalHttpApi::class)
    public interface Header : BadMessage

    /** What the message says about the length of its content is wrong: not a number, two sources that disagree, or content that does not have the length said. */
    @SubclassOptInRequired(InternalHttpApi::class)
    public interface Length : BadMessage

    /** The status of a response is missing, not a number or out of range. */
    @SubclassOptInRequired(InternalHttpApi::class)
    public interface Status : BadMessage
}
