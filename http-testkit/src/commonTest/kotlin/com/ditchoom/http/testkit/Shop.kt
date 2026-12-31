@file:OptIn(com.ditchoom.http.client.HttpBindingApi::class)

package com.ditchoom.http.testkit

import com.ditchoom.http.Method
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpOrigin
import com.ditchoom.http.client.Route
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.call.ReplaySafety

/** The app under test: a shop client over `HttpOrigin`, with two calls. Its own code never changes between recording and replay. */
class Shop(
    private val http: HttpOrigin,
) {
    private val get = Route(Method.Get, ReplaySafety.Safe)
    private val post = Route(Method.Post, ReplaySafety.Unsafe)

    /** `GET /orders?page=N`. */
    suspend fun orders(page: Int): Outcome<String, Failure> =
        http
            .call(get) {
                path("/orders")
                query("page", page.toLong())
            }.read(Bodies.Text)

    /** `GET [path]` as written. */
    suspend fun get(path: String): Outcome<String, Failure> = http.call(get) { path(path) }.read(Bodies.Text)

    /** `POST /orders` with [json]. */
    suspend fun place(json: String): Outcome<String, Failure> =
        http
            .call(post) {
                path("/orders")
                body(Bodies.text("application/json"), json)
            }.read(Bodies.Text)
}
