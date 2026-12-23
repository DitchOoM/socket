package com.ditchoom.http.client

import kotlin.concurrent.atomics.AtomicReference

/**
 * What an origin's connections taught about the version its server speaks over TCP, for as long as the origin is remembered: a [Site]
 * lives until its last connection ended ([Sites.forget]), and a new one starts knowing nothing. The server's own demand for HTTP/1.1
 * ([wantsHttp11]) is the last word for that time: neither a handshake that ends later nor a look at the pool takes it back, and nothing
 * but the origin being forgotten does.
 */
internal class Learning {
    private sealed interface Learned {
        object Nothing : Learned

        /** The server picked HTTP/1.1 in a handshake: true while a connection of that kind is there. */
        object Http11 : Learned

        /** The server ended a request over HTTP/2 or HTTP/3 because it wants HTTP/1.1: it is not asked for those again. */
        object Http11Only : Learned
    }

    private val learned = AtomicReference<Learned>(Learned.Nothing)

    /** A handshake picked HTTP/1.1. */
    fun picksHttp11() = learned.compareAndSet(Learned.Nothing, Learned.Http11).let { }

    /** The server said HTTP_1_1_REQUIRED, or H3_VERSION_FALLBACK. */
    fun demandsHttp11() = learned.store(Learned.Http11Only)

    fun wantsHttp11(): Boolean = learned.load() === Learned.Http11Only

    /** Whether the server is known to speak HTTP/1.1; what a handshake picked is forgotten once [hasConnections] says none is left. */
    fun speaksHttp11(hasConnections: () -> Boolean): Boolean =
        when (learned.load()) {
            Learned.Nothing -> false
            Learned.Http11Only -> true
            Learned.Http11 -> hasConnections() || !learned.compareAndSet(Learned.Http11, Learned.Nothing)
        }
}
