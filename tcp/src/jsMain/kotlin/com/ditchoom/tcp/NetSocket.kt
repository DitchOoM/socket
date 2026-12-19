package com.ditchoom.tcp

import org.khronos.webgl.Uint8Array

@JsModule("net")
@JsNonModule
internal external class Net {
    companion object {
        fun connect(
            options: Options,
            connectListener: () -> Unit,
        ): Socket

        fun createServer(connectionListener: (Socket) -> Unit = definedExternally): Server
    }
}

@JsModule("tls")
@JsNonModule
internal external class NodeTlsModule {
    companion object {
        fun connect(
            tcpOptions: Options,
            connectListener: () -> Unit,
        ): Socket
    }
}

internal external class Server {
    fun address(): IpAddress?

    fun <T> on(
        event: String,
        callback: (T) -> Unit,
    )

    fun on(
        event: String,
        callback: () -> Unit,
    )

    fun close(callback: () -> Unit): Server

    fun removeAllListeners(): Server

    fun removeAllListeners(event: String): Server

    fun unref(): Server

    fun getConnections(callback: (err: Any, count: Int) -> Unit): Server

    fun listen(
        port: Int = definedExternally,
        host: String = definedExternally,
        backlog: Int = definedExternally,
        callback: () -> Unit = definedExternally,
    ): Server

    var listening: Boolean = definedExternally
    var maxConnections: Int = definedExternally
}

internal external class IpAddress {
    val port: Int
    val family: String
    val address: String
}

internal external class Socket {
    var localPort: Int
    var remotePort: Int
    var remoteAddress: String?

    fun write(
        data: Uint8Array,
        callback: () -> Unit,
    ): Boolean

    fun on(
        event: String,
        callback: (Any) -> Unit,
    )

    fun setTimeout(
        timeout: Int,
        callback: (() -> Unit)? = definedExternally,
    ): Socket

    fun setNoDelay(noDelay: Boolean = definedExternally): Socket

    fun pause(): Socket

    fun resume(): Socket

    fun end(callback: () -> Unit): Socket

    fun destroy(): Socket

    fun removeAllListeners(): Socket

    fun unref(): Socket
}

internal class OnRead(
    @JsName("buffer")
    var buffer: (() -> Uint8Array)? = null,
    @JsName("callback")
    var callback: ((Int, Uint8Array) -> Boolean)? = null,
)

@JsName("options")
internal class Options(
    @JsName("port")
    val port: Int,
    @JsName("host")
    val host: String? = null,
    @JsName("onread")
    val onread: OnRead? = null,
    @JsName("rejectUnauthorized")
    val rejectUnauthorized: Boolean = true,
    @JsName("servername")
    val servername: String? = null,
    @JsName("ca")
    val ca: Array<String>? = null,
    /** The ALPN offer, most preferred first; Node puts each name on the wire as its UTF-8 octets. */
    @JsName("ALPNProtocols")
    val alpnProtocols: Array<String>? = null,
)
