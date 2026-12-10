package com.ditchoom.transport

/**
 * Marks the receiver of a connection's block (`ClientSocket.connect { }`, `serve { }`, `QuicConnection.connect { }`): inside
 * a nested block, the outer connection's members are not reachable without a label, so a call never lands on the wrong
 * connection by accident.
 *
 * ```
 * ClientSocket.connect("a.example", 7000) a@{
 *     ClientSocket.connect("b.example", 7000) {
 *         close()          // b, the innermost
 *         this@a.close()   // a, named on purpose
 *     }
 * }
 * ```
 */
@DslMarker
@Target(AnnotationTarget.TYPE, AnnotationTarget.CLASS)
annotation class ConnectionDsl
