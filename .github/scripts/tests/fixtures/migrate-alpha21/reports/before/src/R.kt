package app

import com.ditchoom.quic.QuicConnection

val source = """
    suspend fun a(): Outcome<String>
"""
val message = "returns Outcome<T>"

fun h2(options: Http2ServerOptions) = options.withWorkers(pump)

suspend fun servers() {
    bindHttp3(engine, tls, at) { onRequest { } }
    bindHttp2(security, at) { }
    serveHttp3(connection) { }
    serveHttp2(transport, options, handler)
    quic.close(Shutdown.Immediate)
    quic.abort(QuicError.Application(1u))
    val e = ServerEarlyData.Accepted
    options.withEarlyData(e)
    val pins = LeafPins.AnyOf.of(hash)
    val roots = ServerRoots.System
    val trust = ClientTrust.Anchors(pem)
    val mine = QuicCertificateCheck.VerifiersOnly.of(verifier)
    settings.withHttp3Check(check)
    val f = WebTransportFailure.Offer
    val r = WebTransportRejected(failure)
    val made = HttpResult.NotSent(why)
    val none = NoResponse(why)
    when (failure) {
        is TransportFailure.Refused -> Unit
        is NotSent -> Unit
        else -> Unit
    }
}

suspend fun bindHttp2(security: Any, at: Any) {}
class NotSent(val why: Failure)
val text = "bindHttp3( LeafPins is TransportFailure.X"
// bindHttp3(engine)
private val topicParsed = ClassName("com.ditchoom.outcome", "Outcome").parameterizedBy(ClassName("com.ditchoom.mqtt", "TopicName"))
fun standby(connection: QuicConnection) = connection.changeStandbyLink(StandbyLink.KeepReady)
suspend fun ends(connection: QuicConnection) = connection.close(QuicAppErrorCode(1), "too many")
