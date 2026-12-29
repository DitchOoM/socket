@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.server

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Which requests a server takes, against the goodbye that names the first one it does not (RFC 9114 section 5.2). One word holds both, because a
 * client sends the requests from that one on again elsewhere: one that is served here all the same would be done twice.
 *
 * The word is the largest id taken, or, once [refuseTheRest] was called, the first id refused, told apart by its lowest bit: the id of a stream
 * a client opens in both directions is a multiple of four.
 */
internal class RequestIds {
    private val word = AtomicLong(NONE_YET)

    /** Whether the request on stream [id] is this server's to answer; it is refused, before anything of it is read, when not. */
    fun takes(id: Long): Boolean {
        while (true) {
            val now = word.load()
            if (now and REFUSING != 0L) return id < now - REFUSING
            if (id <= now || word.compareAndSet(now, id)) return true
        }
    }

    /** The id after the largest one taken: no request from that one on is taken any more. The same for every call. */
    fun refuseTheRest(): Long {
        while (true) {
            val now = word.load()
            if (now and REFUSING != 0L) return now - REFUSING
            val first = now + STEP
            if (word.compareAndSet(now, first + REFUSING)) return first
        }
    }

    private companion object {
        /** The ids of the requests of one client are this far apart. */
        const val STEP = 4L

        /** Before any request: the first one refused is then 0. */
        const val NONE_YET = -STEP
        const val REFUSING = 1L
    }
}
