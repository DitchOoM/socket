@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.server

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.Authority
import com.ditchoom.http.Status
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3StreamReader
import com.ditchoom.http.h3.PROTOCOL_WAIT
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.ResetWhy
import com.ditchoom.http.h3.SectionToSend
import com.ditchoom.http.h3.Waiting
import com.ditchoom.http.h3.WaitingFor
import com.ditchoom.http.h3.client.Http3Settings
import com.ditchoom.http.h3.client.webTransport
import com.ditchoom.http.h3.fieldsOfSection
import com.ditchoom.http.h3.resetQuietly
import com.ditchoom.http.h3.webtransport.AvailableProtocols
import com.ditchoom.http.h3.webtransport.Http3WebTransportOffer
import com.ditchoom.http.h3.webtransport.LinkDatagrams
import com.ditchoom.http.h3.webtransport.PeerTransportSeen
import com.ditchoom.http.h3.webtransport.ServedConnect
import com.ditchoom.http.h3.webtransport.SessionAdmit
import com.ditchoom.http.h3.webtransport.SessionRefusedByUs
import com.ditchoom.http.h3.webtransport.SettingsSender
import com.ditchoom.http.h3.webtransport.WebTransportAdvertisement
import com.ditchoom.http.h3.webtransport.WebTransportEndpoint
import com.ditchoom.http.h3.webtransport.WebTransportPeerSupport
import com.ditchoom.http.h3.webtransport.WebTransportServerRefusal
import com.ditchoom.http.h3.webtransport.WebTransportSubprotocols
import com.ditchoom.http.tell
import com.ditchoom.io.within
import com.ditchoom.sansio.Where
import com.ditchoom.transport.TransportConfig
import com.ditchoom.webtransport.WebTransportOffer
import com.ditchoom.webtransport.WebTransportOrigin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

/** Whether a CONNECT was WebTransport's, served here, or the caller's to answer as any other CONNECT. */
internal enum class ConnectServed { Served, NotWebTransport }

/** What waiting for the client's SETTINGS came to. */
private sealed interface ClientSettingsSeen {
    class Got(
        val settings: Http3Settings,
    ) : ClientSettingsSeen

    data object NotInTime : ClientSettingsSeen
}

/**
 * A server's WebTransport CONNECTs (draft-ietf-webtrans-http3-17 §3.2): judged against the client's SETTINGS once they
 * arrived, admitted under the session limit, then offered to [onWebTransport], which answers each once.
 */
internal class WebTransportServing(
    private val endpoint: WebTransportEndpoint,
    private val config: TransportConfig,
    private val clientSettings: Deferred<Http3Settings>,
    private val onWebTransport: suspend (WebTransportOffer) -> Unit,
) {
    /**
     * Serves the Extended CONNECT on [stream] whose `:protocol` is [protocol] and whose decoded [fields] [reader] read;
     * [authority] is the one the request was read to be for; [encode] makes a response section for it. A token this end does not speak is [ConnectServed.NotWebTransport].
     */
    suspend fun serve(
        stream: H3Stream,
        reader: Http3StreamReader,
        fields: List<QpackHeaderField>,
        authority: Authority,
        protocol: String,
        encode: suspend (List<QpackHeaderField>) -> SectionToSend,
    ): ConnectServed {
        if (protocol != LEGACY_TOKEN && protocol != DRAFT17_TOKEN) return ConnectServed.NotWebTransport
        val settings =
            when (val seen = awaitClientSettings()) {
                is ClientSettingsSeen.Got -> seen.settings
                ClientSettingsSeen.NotInTime -> {
                    refused(stream, WebTransportServerRefusal.SettingsNotInTime)
                    stream.resetQuietly(Http3ErrorCode.REQUEST_REJECTED, ResetWhy.SettingsNotInTime)
                    return ConnectServed.Served
                }
            }
        val seen =
            when (val seen = endpoint.peerTransport()) {
                is PeerTransportSeen.Seen -> seen
                is PeerTransportSeen.ConnectionEnded -> return ConnectServed.Served
            }
        val version =
            when (val support = settings.webTransport(SettingsSender.Client, WebTransportEndpoint.LocalReliableReset, seen.transport)) {
                is WebTransportPeerSupport.Supported -> support.version
                // The client asked for a session its own SETTINGS do not support: a malformed request (§3.2).
                is WebTransportPeerSupport.Lacking, is WebTransportPeerSupport.Malformed -> {
                    refused(stream, WebTransportServerRefusal.ClientLacksSupport)
                    stream.resetQuietly(Http3ErrorCode.MESSAGE_ERROR, ResetWhy.PeerLacksWebTransport)
                    return ConnectServed.Served
                }
            }
        if (WebTransportAdvertisement.protocolToken(version) != protocol) return ConnectServed.NotWebTransport
        // Supported means the client allowed datagrams, which is the connection's negotiated answer: the other arm names the same refusal.
        val carried =
            when (val datagrams = seen.datagrams) {
                is LinkDatagrams.Negotiated -> datagrams
                LinkDatagrams.NotNegotiated -> {
                    refused(stream, WebTransportServerRefusal.ClientLacksSupport)
                    stream.resetQuietly(Http3ErrorCode.MESSAGE_ERROR, ResetWhy.PeerLacksWebTransport)
                    return ConnectServed.Served
                }
            }
        val core =
            when (val admitted = endpoint.sessions.admitConnect(stream)) {
                is SessionAdmit.Admitted -> admitted.session
                SessionAdmit.OverLimit, SessionAdmit.GoingAway -> return ConnectServed.Served
            }
        val offer =
            Http3WebTransportOffer(
                authority = authority,
                path = fields.firstOrNull { it.name == ":path" }?.value ?: "/",
                origin =
                    fields.firstOrNull { it.name == "origin" }?.let { WebTransportOrigin.Present(it.value) } ?: WebTransportOrigin.Absent,
                offeredSubprotocols =
                    when (val offered = WebTransportSubprotocols.offeredIn(fields)) {
                        is AvailableProtocols.Offered -> offered.names
                        AvailableProtocols.Ignored -> emptyList()
                    },
                headers = fieldsOfSection(BufferFactory.managed(), fields),
                connect = ServedConnect(core, version, stream, reader, endpoint, carried, config, encode),
            )
        try {
            onWebTransport(offer)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { offer.abandon() }
            throw cancelled
        } catch (_: Throwable) {
            // A handler that threw before answering answered 500; after, its session has ended for it already.
            offer.refuse(Status.InternalServerError).let { }
            return ConnectServed.Served
        }
        offer.refuse(Status.NotFound).let { }
        return ConnectServed.Served
    }

    private fun refused(
        stream: H3Stream,
        why: WebTransportServerRefusal,
    ) = endpoint.link.watch.tell { SessionRefusedByUs(Where.Stream(it, stream.streamId.id), why) }

    // The client's SETTINGS, within the read deadline, unless the connection ends first.
    private suspend fun awaitClientSettings(): ClientSettingsSeen {
        if (!clientSettings.isCompleted) endpoint.link.watch.tell { Waiting(it, WaitingFor.PeerSettings, PROTOCOL_WAIT) }
        return clientSettingsSeen()
    }

    private suspend fun clientSettingsSeen(): ClientSettingsSeen =
        coroutineScope {
            val ended = async { endpoint.link.awaitEnd() }
            try {
                config.clock.within(PROTOCOL_WAIT, { ClientSettingsSeen.NotInTime }) {
                    select<ClientSettingsSeen> {
                        clientSettings.onAwait { ClientSettingsSeen.Got(it) }
                        ended.onAwait { ClientSettingsSeen.NotInTime }
                    }
                }
            } finally {
                ended.cancel()
            }
        }

    private companion object {
        val LEGACY_TOKEN = WebTransportAdvertisement.protocolToken(com.ditchoom.http.h3.webtransport.WebTransportVersion.Legacy)
        val DRAFT17_TOKEN = WebTransportAdvertisement.protocolToken(com.ditchoom.http.h3.webtransport.WebTransportVersion.Draft17)
    }
}
