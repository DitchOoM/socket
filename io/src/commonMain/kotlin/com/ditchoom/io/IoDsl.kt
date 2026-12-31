package com.ditchoom.io

/**
 * Marks the receiver of a handle's block: a connection (`connectTcp { }`, `serve { }`, `QuicConnection.connect { }`),
 * a stream (`openStream { }`), a file scope (`fs.read(path) { }`). Inside a nested block, the outer handle's members are
 * not reachable without a label, so a call never lands on the wrong file or socket by accident.
 *
 * ```kotlin
 * connectTcp(Dial("a.example", 7000), TlsConfig.Default) a@{
 *     connectTcp(Dial("b.example", 7000), TlsConfig.Default) {
 *         close()          // b, the innermost
 *         this@a.close()   // a, named on purpose
 *     }
 * }
 * ```
 *
 * Lent bytes are marked [LentDsl] instead, so `readEach { send(this) }` needs no label.
 */
@DslMarker
@Target(AnnotationTarget.TYPE, AnnotationTarget.CLASS)
annotation class IoDsl

/**
 * Marks lent bytes ([Lent], and a datagram's): a read nested in a read of another link cannot hit the outer bytes by
 * accident, while a handle's members stay reachable inside the read block (an echo is `readEach { send(this) }`).
 */
@DslMarker
@Target(AnnotationTarget.TYPE, AnnotationTarget.CLASS)
annotation class LentDsl
