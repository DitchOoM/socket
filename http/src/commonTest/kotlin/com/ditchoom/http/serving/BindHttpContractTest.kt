package com.ditchoom.http.serving

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.http.h1.server.Http1Client
import com.ditchoom.http.h2.server.Http2Client
import com.ditchoom.http.server.servedBy
import com.ditchoom.tcp.ServerTls
import kotlin.test.fail

/** `bindHttp` on a clear-text port of loopback. */
private val onePort: Served = { handler ->
    bindHttp(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), ServerTls.Plaintext)
        .servedBy { handler() }
        .fold({ it }, { fail("bind failed: $it") })
        .port
}

/** The server contract against `bindHttp`, asked by an HTTP/1.1 client. */
class BindHttpByHttp1ContractTest : ServerContractRows(VersionRig(Http1Client, served = onePort))

/** The server contract against `bindHttp`, asked by an HTTP/2 client. */
class BindHttpByHttp2ContractTest : ServerContractRows(VersionRig(Http2Client, served = onePort))

/** Both versions at once on one port: an HTTP/2 client has a request under way through every row of the HTTP/1.1 client. */
class BindHttpByHttp1BesideHttp2ContractTest : ServerContractRows(VersionRig(Http1Client, beside = listOf(Http2Client), served = onePort))

/** Both versions at once on one port: an HTTP/1.1 client has a request under way through every row of the HTTP/2 client. */
class BindHttpByHttp2BesideHttp1ContractTest : ServerContractRows(VersionRig(Http2Client, beside = listOf(Http1Client), served = onePort))
