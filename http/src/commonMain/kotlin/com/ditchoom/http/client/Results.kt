package com.ditchoom.http.client

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpFailure
import com.ditchoom.sansio.Failure
import com.ditchoom.sansio.call.CallException
import com.ditchoom.sansio.call.CallResult

/**
 * An HTTP call's answer: `Ok(value)` for a 2xx decoded, or `Failed` with why. A status the call does not take is
 * `HttpFailure.Answered` (its status, its body decoded on demand with [body]); a call that could not get an answer is
 * one of the `Unavailable` / `Closed` leaves. What a generated method declared `HttpResult<T>` returns.
 */
public typealias HttpResult<T> = CallResult<T, HttpFailure>

/**
 * What a generated method declared to return `T` throws when the call fails: [reason] is the same failure the
 * `HttpResult<T>` form would have answered. A cancellation is never wrapped in one.
 */
@ExperimentalHttpApi
public class HttpException(
    public val reason: HttpFailure,
) : CallException() {
    override val failure: Failure
        get() =
            when (val f = reason) {
                is HttpFailure.Unavailable -> f
                is HttpFailure.Closed -> f
                is HttpFailure.Rejected -> f
            }

    override val message: String get() = reason.toString()

    override fun toString(): String = "HttpException($reason)"
}

/** The value, or [HttpException] with the failure. */
@ExperimentalHttpApi
public fun <T> HttpResult<T>.orThrow(): T =
    when (this) {
        is CallResult.Ok -> value
        is CallResult.Failed -> throw HttpException(failure)
    }
