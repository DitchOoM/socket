package com.ditchoom.http.api

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Status
import kotlin.jvm.JvmInline

/** A 2xx [status], for a success made by hand (a fake, an interceptor's answer): no other status can be said there. */
@ExperimentalHttpApi
@JvmInline
public value class SuccessStatus private constructor(
    public val status: Status,
) {
    override fun toString(): String = status.toString()

    public companion object {
        public val Ok: SuccessStatus = SuccessStatus(Status.Ok)
        public val Created: SuccessStatus = SuccessStatus(Status.Created)
        public val Accepted: SuccessStatus = SuccessStatus(Status.Accepted)
        public val NonAuthoritativeInformation: SuccessStatus = SuccessStatus(Status.NonAuthoritativeInformation)
        public val NoContent: SuccessStatus = SuccessStatus(Status.NoContent)
        public val ResetContent: SuccessStatus = SuccessStatus(Status.ResetContent)
        public val PartialContent: SuccessStatus = SuccessStatus(Status.PartialContent)
    }
}
