package com.ditchoom.http.h1

import com.ditchoom.http.h1.testkit.Http1ClientFactory
import com.ditchoom.http.h1.testkit.contract.Http1KeepAliveContract
import com.ditchoom.http.h1.testkit.contract.Http1RequestFramingContract
import com.ditchoom.http.h1.testkit.contract.Http1ResponseFramingContract
import com.ditchoom.http.h1.testkit.contract.Http1TruncationContract
import com.ditchoom.http.h1.testkit.contract.Http1TunnelContract

// The HTTP/1.1 client contracts of `:http1-testkit`, run on this module's own client: the suites other engines run, dogfooded here.

private val h1Clients = Http1ClientFactory { settings -> H1ClientEngine(H1Client(settings, testMemory)) }

/** [Http1KeepAliveContract] on [H1Client]. */
class H1ClientKeepAliveContractTest : Http1KeepAliveContract(h1Clients)

/** [Http1RequestFramingContract] on [H1Client]. */
class H1ClientRequestFramingContractTest : Http1RequestFramingContract(h1Clients)

/** [Http1ResponseFramingContract] on [H1Client]. */
class H1ClientResponseFramingContractTest : Http1ResponseFramingContract(h1Clients)

/** [Http1TunnelContract] on [H1Client]. */
class H1ClientTunnelContractTest : Http1TunnelContract(h1Clients)

/** [Http1TruncationContract] on [H1Client]. */
class H1ClientTruncationContractTest : Http1TruncationContract(h1Clients)
