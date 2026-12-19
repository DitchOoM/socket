@file:OptIn(com.ditchoom.http.ExperimentalHttpApi::class, com.ditchoom.http.client.HttpBindingApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package fp.app

import kotlinx.coroutines.SupervisorJob
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.http.client.http
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.Method
import com.ditchoom.http.client.Authority
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.Http
import com.ditchoom.http.client.Route
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.tcp.transport
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.ditchoom.address.Dial

// One HTTP/1.1 GET of "/" on a plain TCP transport: the HTTP client a consumer links (Http, Route, Bodies.Text).
fun probe(n: Int, s: String): String {
    CoroutineScope(Dispatchers.Default).launch {
        val http = ConnectionScope(CoroutineScope(SupervisorJob())).http(TcpConnection.transport(Dial(s, n), TransportConfig.Default), Authority(s), BufferFactory.managed())
        val ex = http.begin(Route(Method.Get, ReplaySafety.Safe))
        ex.path("/")
        ex.read(Bodies.Text)
        http.shutdown(Shutdown.Immediate)
    }
    return s
}
