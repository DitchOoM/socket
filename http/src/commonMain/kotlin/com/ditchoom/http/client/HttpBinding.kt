@file:MustUseReturnValues

package com.ditchoom.http.client

import com.ditchoom.http.CallFailed
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.api.HttpResultOr
import com.ditchoom.http.api.WithHead
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.FieldName
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.jvm.JvmInline

/** The request of an [HttpOrigin.call] while it is built: its target, fields and content. */
@ExperimentalHttpApi
@HttpBindingApi
@JvmInline
public value class RequestBuilding
    @PublishedApi
    internal constructor(
        private val exchange: Exchange,
    ) {
        /** Appends [literal] to the target as it is: a path or query part checked when the API was processed. */
        public fun path(literal: String): Unit = exchange.path(literal)

        /**
         * Appends [value] as one percent-encoded path segment.
         *
         * A value that makes the segment `.` or `..` is refused once the request is said, with [com.ditchoom.http.InvalidSyntax]: a server would
         * answer for another path, and no escape changes that.
         */
        public fun segment(value: CharSequence): Unit = exchange.segment(value)

        /** Appends [value] as a path segment: its decimal digits. */
        public fun segment(value: Long): Unit = exchange.segment(value)

        /** Appends [value], already percent-encoded, to the path; `/` stays a separator. */
        public fun rawPath(value: CharSequence): Unit = exchange.rawPath(value)

        /** Adds the query parameter [name]=[value], both percent-encoded. */
        public fun query(
            name: String,
            value: CharSequence,
        ): Unit = exchange.query(name, value)

        /** Adds the query parameter [name]=[value] in decimal. */
        public fun query(
            name: String,
            value: Long,
        ): Unit = exchange.query(name, value)

        /**
         * Adds the field [name]: [value]. `Idempotency-Key` makes the call replay-safe.
         *
         * @throws com.ditchoom.http.InvalidSyntax when [value] is not a field value.
         * @throws FieldReserved when [name] is one the connection writes itself.
         */
        public fun header(
            name: FieldName,
            value: CharSequence,
        ): Unit = exchange.header(name, value)

        /** Adds the field [name] with [value] in decimal. */
        public fun header(
            name: FieldName,
            value: Long,
        ): Unit = exchange.header(name, value)

        /** The request's content: [value] written by [encoder], now (off a main thread), and kept for a retry. */
        public suspend fun <B> body(
            encoder: BodyEncoder<B>,
            value: B,
        ): Unit = exchange.body(encoder, value)
    }

/** The request of an [HttpOrigin.call] once it is built: one of these sends it and reads the answer. */
@ExperimentalHttpApi
@HttpBindingApi
@JvmInline
@Suppress("UNCHECKED_CAST")
public value class BuiltRequest
    @PublishedApi
    internal constructor(
        @PublishedApi internal val exchange: Exchange,
    ) {
        /**
         * Runs the call through the client's interceptors and answers: the content decoded by [decoder] for a 2xx, else
         * why not. A response with no length is whole when the server closes (see [HttpOrigin]). The request goes back to the client
         * when this returns.
         */
        @Suppress("UNCHECKED_CAST")
        public suspend inline fun <T : Any> read(decoder: BodyDecoder<T>): Outcome<T, CallFailed> {
            // Inlined: a suspend function that answers an Outcome is never a tail call on the JVM, so the generated method
            // has a frame, and the wait for the response is in that one. Each verb is whole in itself: one that called another would add a
            // field to that frame.
            if (exchange.start(decoder)) suspendCancellableCoroutine { exchange.submit(it) }
            if (!exchange.settle(currentCoroutineContext())) exchange.finish()
            return exchange.take() as Outcome<T, CallFailed>
        }

        /**
         * [read], answered as an [HttpResult]: the exact status of a success, every other status as its case with the response's head
         * and the start of its content, content that does not decode as `Unreadable` (a copy of its start, as far as [HttpSettings.evidence] keeps it for one failure), a
         * request that never left as `NotSent` and one that left without a usable response as `NoResponse`. Never throws for the
         * network; a cancelled caller still gets its `CancellationException`.
         */
        public suspend inline fun <T : Any> readResult(decoder: BodyDecoder<T>): HttpResult<T> {
            exchange.asResult()
            if (exchange.start(decoder)) suspendCancellableCoroutine { exchange.submit(it) }
            if (!exchange.settle(currentCoroutineContext())) exchange.finish()
            return exchange.resulted(false, emptyMap()) as HttpResult<T>
        }

        /**
         * [readResult] for a call with its own error type: a status [declared] names (code to [DeclaredStatus]) comes back as
         * [HttpResultOr.Refused], its content read when the case has a decoder; content that does not decode is `Unreadable`.
         */
        public suspend inline fun <T : Any, E : Any> readResultOr(
            decoder: BodyDecoder<T>,
            declared: Map<Int, DeclaredStatus<E>>,
        ): HttpResultOr<T, E> {
            exchange.asResult()
            exchange.declares(declared)
            if (exchange.start(decoder)) suspendCancellableCoroutine { exchange.submit(it) }
            if (!exchange.settle(currentCoroutineContext())) exchange.finish()
            return exchange.resulted(false, declared) as HttpResultOr<T, E>
        }

        /** [readResult] whose success also holds the response's head. */
        public suspend inline fun <T : Any> readResultWithHead(decoder: BodyDecoder<T>): HttpResult<WithHead<T>> {
            exchange.asResult()
            exchange.asksHead()
            if (exchange.start(decoder)) suspendCancellableCoroutine { exchange.submit(it) }
            if (!exchange.settle(currentCoroutineContext())) exchange.finish()
            return exchange.resulted(true, emptyMap()) as HttpResult<WithHead<T>>
        }

        /** [readResultOr] whose success also holds the response's head. */
        public suspend inline fun <T : Any, E : Any> readResultOrWithHead(
            decoder: BodyDecoder<T>,
            declared: Map<Int, DeclaredStatus<E>>,
        ): HttpResultOr<WithHead<T>, E> {
            exchange.asResult()
            exchange.asksHead()
            exchange.declares(declared)
            if (exchange.start(decoder)) suspendCancellableCoroutine { exchange.submit(it) }
            if (!exchange.settle(currentCoroutineContext())) exchange.finish()
            return exchange.resulted(true, declared) as HttpResultOr<WithHead<T>, E>
        }

        /**
         * Runs the call and lends a 2xx to [read], which reads its content in place as it comes ([HttpResponse.body]) and answers the call's value;
         * any other answer is its own case, and [read] does not run. However [read] is left (a value, a throw, a cancel, a `return` from the
         * function around the call) the connection goes back: used again when the content was read to its end, or nearly.
         */
        @com.ditchoom.io.ExperimentalIoApi
        public suspend inline fun <T> readLent(read: HttpResponse.() -> T): HttpResult<T> {
            // As [read]: the wait for the head is in the generated method's own frame.
            if (exchange.startLent()) suspendCancellableCoroutine { exchange.submit(it) }
            if (!exchange.settleLent(currentCoroutineContext())) exchange.finishLent()
            return exchange.lentOrOver().reading(read)
        }
    }
