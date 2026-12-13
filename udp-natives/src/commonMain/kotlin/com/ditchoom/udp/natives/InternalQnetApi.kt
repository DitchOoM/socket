package com.ditchoom.udp.natives

/**
 * Marks `qnet`'s bindings, the JVM and Android face of the datagram engine's native library. They are public so the
 * engine modules can reach them; they are not an API an application calls.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "qnet's bindings belong to the datagram engine; an application opens a datagram channel instead.",
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR,
)
annotation class InternalQnetApi
