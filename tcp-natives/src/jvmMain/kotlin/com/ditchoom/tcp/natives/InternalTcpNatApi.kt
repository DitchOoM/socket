package com.ditchoom.tcp.natives

/**
 * Marks the bindings of `libditchoom_tcpnat`, the JVM face of the TCP connection's native calls. They are public so `:tcp` can
 * reach them; they are not an API an application calls.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "tcpnat's bindings belong to the TCP connection; an application opens a connection instead.",
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR,
)
annotation class InternalTcpNatApi
