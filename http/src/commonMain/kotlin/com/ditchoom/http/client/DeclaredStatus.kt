package com.ditchoom.http.client

import com.ditchoom.http.ExperimentalHttpApi

/**
 * What a call's own error type does with one status it declares (`@StatusCode`): the generated client builds a map of these once.
 * [Fixed] is a case that stands for the status alone (an object): the content is ignored. [Decoded] is a case that is read from the
 * content (a class with fields, or a sealed type under one status): content that does not decode is an `Unreadable` result.
 */
@ExperimentalHttpApi
@HttpBindingApi
public sealed class DeclaredStatus<out E : Any> {
    /** The status is [case], whatever its content. */
    public class Fixed<out E : Any>(
        public val case: E,
    ) : DeclaredStatus<E>()

    /** The status is whatever [decoder] makes of the whole content. */
    public class Decoded<out E : Any>(
        public val decoder: BodyDecoder<E>,
    ) : DeclaredStatus<E>()
}

/** Nothing was read for a declared status. */
internal object NoDeclared
