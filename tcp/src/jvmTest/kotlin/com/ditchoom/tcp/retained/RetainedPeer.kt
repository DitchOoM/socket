package com.ditchoom.tcp.retained

import com.ditchoom.tcp.testServerTlsContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.Semaphore
import javax.net.ssl.SSLServerSocket
import kotlin.system.exitProcess

/**
 * The other end of a retained-memory measurement, in a JVM of its own so its connections' memory is not the measured
 * process's. Speaks over stdin and stdout, and dies with its parent (stdin closing):
 *
 * - `serve plain` listens and echoes every byte back, prints `PORT <p>`; `serve tls` the same over TLS (one virtual thread each).
 *   Per line on stdin, `<count>`: prints `ACCEPTED <count>` once it has accepted that many connections in all.
 * - `dial <port> [tls]` then, per line on stdin, `<count>`: opens [count] more connections to that port (TLS with `tls`, trusting any certificate), each sending one byte and
 *   reading it back, and holds them all; prints `DONE <total>` after each line.
 */
internal object RetainedPeer {
    private val held = ArrayList<Any>()

    /** One permit for each connection accepted and not yet told of. */
    private val accepted = Semaphore(0)

    @JvmStatic
    fun main(args: Array<String>) {
        val stdin = BufferedReader(InputStreamReader(System.`in`))
        Thread {
            var told = 0
            // The parent's death ends us: no connection outlives its test.
            while (true) {
                val line = stdin.readLine() ?: break
                if (args[0] == "dial") {
                    try {
                        dial(args[1].toInt(), line.trim().toInt(), tls = args.getOrNull(2) == "tls")
                    } catch (e: Throwable) {
                        println("FAIL $e")
                        System.out.flush()
                    }
                } else {
                    val total = line.trim().toInt()
                    accepted.acquire(total - told)
                    told = total
                    println("ACCEPTED $total")
                    System.out.flush()
                }
            }
            Runtime.getRuntime().halt(0)
        }.also { it.isDaemon = true }.start()
        when (args[0]) {
            "serve" -> if (args[1] == "tls") serveTls() else servePlain()
            "dial" -> {
                println("READY")
                System.out.flush()
                Thread.sleep(Long.MAX_VALUE)
            }
            else -> exitProcess(2)
        }
    }

    private fun servePlain() {
        val selector = Selector.open()
        val listener = ServerSocketChannel.open().bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 4096)
        listener.configureBlocking(false)
        listener.register(selector, SelectionKey.OP_ACCEPT)
        println("PORT ${(listener.localAddress as InetSocketAddress).port}")
        System.out.flush()
        val buffer = ByteBuffer.allocate(4096)
        while (true) {
            selector.select()
            val keys = selector.selectedKeys().iterator()
            while (keys.hasNext()) {
                val key = keys.next()
                keys.remove()
                if (key.isAcceptable) {
                    val channel = listener.accept() ?: continue
                    accepted.release()
                    channel.configureBlocking(false)
                    channel.register(selector, SelectionKey.OP_READ)
                } else if (key.isReadable) {
                    val channel = key.channel() as SocketChannel
                    buffer.clear()
                    val n =
                        try {
                            channel.read(buffer)
                        } catch (_: Exception) {
                            -1
                        }
                    if (n < 0) {
                        key.cancel()
                        channel.close()
                    } else {
                        buffer.flip()
                        while (buffer.hasRemaining()) channel.write(buffer)
                    }
                }
            }
        }
    }

    private fun serveTls() {
        val server =
            testServerTlsContext().serverSocketFactory.createServerSocket(0, 4096, InetAddress.getLoopbackAddress()) as SSLServerSocket
        println("PORT ${server.localPort}")
        System.out.flush()
        while (true) {
            val peer = server.accept()
            accepted.release()
            kotlin.concurrent.thread(isDaemon = true) {
                try {
                    val input = peer.getInputStream()
                    val output = peer.getOutputStream()
                    val chunk = ByteArray(1024)
                    while (true) {
                        val n = input.read(chunk)
                        if (n < 0) break
                        output.write(chunk, 0, n)
                        output.flush()
                    }
                } catch (_: Exception) {
                    // the measured side went away
                }
            }
        }
    }

    private val trustAll: javax.net.ssl.SSLContext by lazy {
        javax.net.ssl.SSLContext.getInstance("TLS").apply {
            init(
                null,
                arrayOf<javax.net.ssl.TrustManager>(
                    object : javax.net.ssl.X509TrustManager {
                        override fun checkClientTrusted(
                            chain: Array<out java.security.cert.X509Certificate>?,
                            authType: String?,
                        ) = Unit

                        override fun checkServerTrusted(
                            chain: Array<out java.security.cert.X509Certificate>?,
                            authType: String?,
                        ) = Unit

                        override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
                    },
                ),
                null,
            )
        }
    }

    private fun dial(
        port: Int,
        total: Int,
        tls: Boolean,
    ) {
        val loopback = InetAddress.getLoopbackAddress()
        repeat(total) {
            val socket = if (tls) trustAll.socketFactory.createSocket(loopback, port) else Socket(loopback, port)
            // The byte follows the client's Finished: with Nagle's algorithm it waits for the server's delayed ACK, 40 ms a connection on Linux.
            socket.tcpNoDelay = true
            socket.getOutputStream().write(1)
            socket.getOutputStream().flush()
            check(socket.getInputStream().read() == 1) { "no echo" }
            synchronized(held) { held += socket }
        }
        println("DONE ${held.size}")
        System.out.flush()
    }
}
