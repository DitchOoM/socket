@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.buffer.withNativeAddress
import com.ditchoom.tcp.linux.OPENSSL_init_ssl
import com.ditchoom.tcp.linux.SSL_CTX
import com.ditchoom.tcp.linux.SSL_CTX_free
import com.ditchoom.tcp.linux.SSL_CTX_load_verify_locations
import com.ditchoom.tcp.linux.SSL_CTX_new
import com.ditchoom.tcp.linux.SSL_CTX_set_default_verify_paths
import com.ditchoom.tcp.linux.SSL_CTX_set_mode
import com.ditchoom.tcp.linux.SSL_CTX_set_session_cache_mode
import com.ditchoom.tcp.linux.SSL_CTX_set_session_id_context
import com.ditchoom.tcp.linux.SSL_MODE_ACCEPT_MOVING_WRITE_BUFFER
import com.ditchoom.tcp.linux.SSL_SESS_CACHE_SERVER
import com.ditchoom.tcp.linux.TLS_server_method
import com.ditchoom.tcp.linux.alpn_preference
import com.ditchoom.tcp.linux.alpn_preference_free
import com.ditchoom.tcp.linux.ssl_ctx_ask_for_client_certificate
import com.ditchoom.tcp.linux.ssl_ctx_pick_alpn
import com.ditchoom.tcp.linux.ssl_ctx_root_count
import com.ditchoom.tcp.linux.ssl_ctx_set_min_version
import com.ditchoom.tcp.linux.ssl_ctx_trust_only
import com.ditchoom.tcp.linux.ssl_ctx_trust_too
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TlsSetupStep
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.TrustedRoots
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.toCPointer
import platform.posix.memcpy
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What a bound TLS server shares between its connections: one server `SSL_CTX` (so one session cache: resumption works across
 * connections) holding the identity, the ALPN preference, the minimum version and the client-certificate trust. Freed by its
 * last holder; the maker is one, and each connection holds it until its `SSL` is freed.
 */
internal class LinuxServerTls private constructor(
    val config: TlsServerConfig,
    val pointer: CPointer<SSL_CTX>,
    private val alpn: CPointer<alpn_preference>?,
    /** The roots a client's chain is checked against; reported when one is refused. */
    val trustStore: TrustStoreUsed,
) {
    private val holders = AtomicInt(1)

    /** Counts one more holder in; false once the last has left. */
    fun hold(): Boolean {
        while (true) {
            val now = holders.load()
            if (now == 0) return false
            if (holders.compareAndSet(now, now + 1)) return true
        }
    }

    fun release() {
        if (holders.addAndFetch(-1) != 0) return
        SSL_CTX_free(pointer)
        alpn_preference_free(alpn)
    }

    companion object {
        /** Reads [config]'s identity and trust, once. Throws [TransportFailure.Tls.IdentityUnusable] for a bad identity or anchors. */
        fun of(config: TlsServerConfig): LinuxServerTls {
            OPENSSL_init_ssl(0u, null)
            val method = TLS_server_method() ?: throw TransportException(TlsFault.SetupFailed(TlsSetupStep.ServerMethod))
            val context = SSL_CTX_new(method) ?: throw TransportException(TlsFault.SetupFailed(TlsSetupStep.Context))
            var alpn: CPointer<alpn_preference>? = null
            try {
                // A write that waits may go on from a copy of its bytes.
                SSL_CTX_set_mode(context, SSL_MODE_ACCEPT_MOVING_WRITE_BUFFER.convert()).let { }
                useIdentity(config.identity, context, null)
                val minimum = config.minimumVersion.minor
                if (ssl_ctx_set_min_version(context, minimum) != 1) {
                    throw TransportException(
                        TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.ServerTlsUnsupported),
                    )
                }
                SSL_CTX_set_session_cache_mode(context, SSL_SESS_CACHE_SERVER)
                memScoped {
                    val id = "ditchoom-tcp-server".cstr.getPointer(this)
                    SSL_CTX_set_session_id_context(context, id.reinterpret<UByteVar>(), "ditchoom-tcp-server".length.convert())
                }
                alpn = pickAlpn(context, config)
                val trust = trustClients(context, config.clientAuth)
                return LinuxServerTls(config, context, alpn, trust)
            } catch (e: Throwable) {
                SSL_CTX_free(context)
                alpn_preference_free(alpn)
                throw e
            }
        }

        /** The server's preference in ALPN's wire form; always installed, so a client's offer is known even when nothing is picked. */
        private fun pickAlpn(
            context: CPointer<SSL_CTX>,
            config: TlsServerConfig,
        ): CPointer<alpn_preference> =
            memScoped {
                var total = 0
                for (protocol in config.applicationProtocols) total += 1 + protocol.octets
                val wire = allocArray<UByteVar>(total + 1)
                var at = 0
                for (protocol in config.applicationProtocols) {
                    wire[at++] = protocol.octets.toUByte()
                    memcpy(wire + at, protocol.name.cstr.getPointer(this), protocol.octets.convert())
                    at += protocol.octets
                }
                ssl_ctx_pick_alpn(context, wire, total.convert())
                    ?: throw TransportException(TlsFault.SetupFailed(TlsSetupStep.AlpnOffer))
            }

        private fun trustClients(
            context: CPointer<SSL_CTX>,
            auth: ClientAuth,
        ): TrustStoreUsed {
            val (trust, required) =
                when (auth) {
                    ClientAuth.None -> return TrustStoreUsed.NotReported
                    is ClientAuth.Optional -> auth.trust to false
                    is ClientAuth.Required -> auth.trust to true
                }
            val used =
                when (trust) {
                    TrustedRoots.System -> systemTrust(context)
                    // Only these certificates: the store is replaced, the host's trust is never read.
                    is TrustedRoots.Only -> {
                        read(trust.certificates) { pem, length -> ssl_ctx_trust_only(context, pem.toCPointer(), length) }
                        TrustStoreUsed.SuppliedAnchors
                    }
                    is TrustedRoots.SystemAnd -> {
                        systemTrust(context).let { }
                        read(trust.certificates) { pem, length -> ssl_ctx_trust_too(context, pem.toCPointer(), length) }
                        TrustStoreUsed.SystemAndSupplied
                    }
                }
            ssl_ctx_ask_for_client_certificate(context, if (required) 1 else 0)
            return used
        }

        /** Has [into] read the app's [certificates]; every one of them has to be. */
        private inline fun read(
            certificates: List<String>,
            into: (pem: Long, length: Int) -> Int,
        ) {
            if (certificates.joinToString("").toReadBuffer().withNativeAddress(into) != certificates.size) {
                throw TransportException(TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.Unreadable))
            }
        }

        /** The same CA files the client trusts, else the TLS library's default paths. */
        private fun systemTrust(context: CPointer<SSL_CTX>): TrustStoreUsed {
            for (location in CA_LOCATIONS) {
                if (SSL_CTX_load_verify_locations(context, location.file, location.directory) == 1) {
                    return location.used(ssl_ctx_root_count(context))
                }
            }
            if (SSL_CTX_set_default_verify_paths(context) == 1) return TrustStoreUsed.DefaultPaths(ssl_ctx_root_count(context))
            throw TransportException(TlsFault.SetupFailed(TlsSetupStep.ClientTrustStore))
        }
    }
}

/** A listener's own hold on its [LinuxServerTls], let go of once: by the close, or at once when the listener was closed while it was made. */
internal class ListenerTls {
    private sealed interface State {
        data object None : State

        class Kept(
            val tls: LinuxServerTls,
        ) : State

        data object Closed : State
    }

    private val state = AtomicReference<State>(State.None)

    /** Takes over the caller's hold on [tls]. */
    fun keep(tls: LinuxServerTls) {
        if (!state.compareAndSet(State.None, State.Kept(tls))) tls.release()
    }

    fun close() {
        when (val last = state.exchange(State.Closed)) {
            is State.Kept -> last.tls.release()
            State.None, State.Closed -> Unit
        }
    }
}
