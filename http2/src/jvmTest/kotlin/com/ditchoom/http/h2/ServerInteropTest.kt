@file:OptIn(com.ditchoom.http.ExperimentalHttpApi::class)

package com.ditchoom.http.h2

import io.netty.bootstrap.Bootstrap
import io.netty.buffer.Unpooled
import io.netty.channel.Channel
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.ChannelInitializer
import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.nio.NioIoHandler
import io.netty.channel.socket.nio.NioSocketChannel
import io.netty.handler.codec.http2.DefaultHttp2DataFrame
import io.netty.handler.codec.http2.DefaultHttp2Headers
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame
import io.netty.handler.codec.http2.Http2DataFrame
import io.netty.handler.codec.http2.Http2FrameCodecBuilder
import io.netty.handler.codec.http2.Http2HeadersFrame
import io.netty.handler.codec.http2.Http2MultiplexHandler
import io.netty.handler.codec.http2.Http2StreamChannel
import io.netty.handler.codec.http2.Http2StreamChannelBootstrap
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

/** Real HTTP/2 clients against the server over loopback TCP (prior knowledge, RFC 9113 §3.3): OkHttp and Netty. */
class ServerInteropTest {
    @Test
    fun okHttpGetAndPostAreServed() {
        H2TestServer().use { server ->
            val client = OkHttpClient.Builder().protocols(listOf(Protocol.H2_PRIOR_KNOWLEDGE)).build()
            try {
                client.newCall(Request.Builder().url("http://127.0.0.1:${server.port}/a?b=1").build()).execute().use {
                    assertEquals(Protocol.H2_PRIOR_KNOWLEDGE, it.protocol)
                    assertEquals(200, it.code)
                    assertEquals("h2-server", it.header("x-served-by"))
                    assertEquals("GET /a?b=1 ", it.body.string())
                }
                val big = "0123456789".repeat(20_000)
                val post =
                    Request
                        .Builder()
                        .url(
                            "http://127.0.0.1:${server.port}/up",
                        ).post(big.toRequestBody("text/plain".toMediaType()))
                        .build()
                client.newCall(post).execute().use {
                    assertEquals(200, it.code)
                    assertEquals("POST /up $big", it.body.string())
                }
                // The same connection serves a second round: streams 1, 3, 5 on one socket.
                repeat(5) { i ->
                    client.newCall(Request.Builder().url("http://127.0.0.1:${server.port}/n$i").build()).execute().use {
                        assertEquals("GET /n$i ", it.body.string())
                    }
                }
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }

    @Test
    fun nettyClientGetAndPostAreServed() {
        H2TestServer().use { server ->
            val group = MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory())
            try {
                val channel: Channel =
                    Bootstrap()
                        .group(group)
                        .channel(NioSocketChannel::class.java)
                        .handler(
                            object : ChannelInitializer<NioSocketChannel>() {
                                override fun initChannel(ch: NioSocketChannel) {
                                    ch.pipeline().addLast(
                                        Http2FrameCodecBuilder.forClient().build(),
                                        Http2MultiplexHandler(object : ChannelInboundHandlerAdapter() {}),
                                    )
                                }
                            },
                        ).connect(InetSocketAddress("127.0.0.1", server.port))
                        .sync()
                        .channel()
                val get = exchange(channel, "GET", "/netty", null)
                assertEquals("200|GET /netty ", get.get(10, TimeUnit.SECONDS))
                val post = exchange(channel, "POST", "/n/up", "x".repeat(70_000))
                assertEquals("200|POST /n/up " + "x".repeat(70_000), post.get(10, TimeUnit.SECONDS))
            } finally {
                group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync()
            }
        }
    }

    private fun exchange(
        channel: Channel,
        method: String,
        path: String,
        body: String?,
    ): CompletableFuture<String> {
        val result = CompletableFuture<String>()
        val status = StringBuilder()
        val text = StringBuilder()
        val stream =
            Http2StreamChannelBootstrap(channel)
                .handler(
                    object : ChannelInboundHandlerAdapter() {
                        override fun channelRead(
                            ctx: ChannelHandlerContext,
                            msg: Any,
                        ) {
                            var end = false
                            if (msg is Http2HeadersFrame) {
                                if (status.isEmpty()) status.append(msg.headers().status())
                                end = msg.isEndStream
                            } else if (msg is Http2DataFrame) {
                                text.append(msg.content().toString(Charsets.ISO_8859_1))
                                end = msg.isEndStream
                            }
                            io.netty.util.ReferenceCountUtil
                                .release(msg)
                            if (end) result.complete("$status|$text")
                        }

                        override fun exceptionCaught(
                            ctx: ChannelHandlerContext,
                            cause: Throwable,
                        ) {
                            result.completeExceptionally(cause)
                        }
                    },
                ).open()
                .sync()
                .now as Http2StreamChannel
        val headers =
            DefaultHttp2Headers()
                .method(method)
                .path(path)
                .scheme("http")
                .authority("h")
        stream.write(DefaultHttp2HeadersFrame(headers, body == null))
        if (body != null) stream.write(DefaultHttp2DataFrame(Unpooled.copiedBuffer(body, Charsets.ISO_8859_1), true))
        stream.flush()
        return result
    }
}
