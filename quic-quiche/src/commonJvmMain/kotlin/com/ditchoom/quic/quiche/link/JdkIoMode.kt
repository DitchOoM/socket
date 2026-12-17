package com.ditchoom.quic.quiche.link

/**
 * Which sockets a JVM runs QUIC on, chosen once per process by the system property `quiche.test.stack`, which only tests
 * set. Nothing sets it in a shipped build: the default is [Shipping], the platform's own choice (`qnet` where it has a poller,
 * NIO on Windows).
 */
internal enum class JdkIoMode {
    /** What ships. */
    Shipping,

    /** The JDK stack with [com.ditchoom.quic.quiche.core.udp.NioOneByOne]: the control for [Link], and what Windows runs. */
    JdkNio,

    /** The JDK stack with [LinkBatchIo]: QUIC over a [com.ditchoom.io.datagram.DatagramLink]. */
    Link,
    ;

    companion object {
        /** The mode of this process. */
        val current: JdkIoMode by lazy {
            when (System.getProperty("quiche.test.stack")) {
                "jdk-nio" -> JdkNio
                "jdk-link" -> Link
                else -> Shipping
            }
        }
    }
}
