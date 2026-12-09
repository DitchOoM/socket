@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.socket.tcp

import com.ditchoom.socket.SSLProtocolException
import com.ditchoom.socket.TlsConfig
import com.ditchoom.socket.TrustStoreUsed
import com.ditchoom.socket.linux.SSL
import com.ditchoom.socket.linux.SSL_CTX
import com.ditchoom.socket.linux.SSL_CTX_free
import com.ditchoom.socket.linux.SSL_CTX_load_verify_locations
import com.ditchoom.socket.linux.SSL_CTX_new
import com.ditchoom.socket.linux.SSL_CTX_sess_set_new_cb
import com.ditchoom.socket.linux.SSL_CTX_set_default_verify_paths
import com.ditchoom.socket.linux.SSL_CTX_set_session_cache_mode
import com.ditchoom.socket.linux.SSL_SESSION
import com.ditchoom.socket.linux.SSL_SESSION_free
import com.ditchoom.socket.linux.SSL_SESSION_should_be_single_use
import com.ditchoom.socket.linux.SSL_SESS_CACHE_CLIENT
import com.ditchoom.socket.linux.SSL_get1_session
import com.ditchoom.socket.linux.SSL_get_ex_data
import com.ditchoom.socket.linux.SSL_session_reused
import com.ditchoom.socket.linux.SSL_set_ex_data
import com.ditchoom.socket.linux.SSL_set_session
import com.ditchoom.socket.linux.TLS_client_method
import com.ditchoom.socket.linux.ssl_ctx_root_count
import com.ditchoom.socket.linux.ssl_ctx_set_verify_peer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.staticCFunction
import platform.posix.stat
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** One CA file and the hashed directory beside it, as a distribution lays them out. */
internal class CaLocation(
    val file: String,
    val directory: String,
)

/** Debian/Ubuntu, RHEL/Fedora/CentOS, OpenSUSE, Alpine/Arch. */
private val CA_LOCATIONS =
    listOf(
        CaLocation("/etc/ssl/certs/ca-certificates.crt", "/etc/ssl/certs"),
        CaLocation("/etc/pki/tls/certs/ca-bundle.crt", "/etc/pki/tls/certs"),
        CaLocation("/etc/ssl/ca-bundle.pem", "/etc/ssl/certs"),
        CaLocation("/etc/ssl/cert.pem", "/etc/ssl/certs"),
    )

/**
 * The contexts client connections share, as the JVM's do: one for each set of checks a [TlsConfig] turns off, until the
 * CA files change, which drops them, sessions and all. Lock-free.
 */
internal class LinuxTlsContexts(
    private val locations: List<CaLocation> = CA_LOCATIONS,
) {
    private val shared = AtomicReference<Map<TlsConfig, LinuxTlsContext>>(emptyMap())

    /** The context for a connection with [config], which releases it when done. */
    fun of(config: TlsConfig): LinuxTlsContext {
        val checks = config.withApplicationProtocols(emptyList())
        while (true) {
            val now = shared.load()
            val files = CaFilesAsOf(locations)
            val current = now[checks]
            if (current != null && current.files == files) {
                // Not held: it was dropped since, and the map no longer has it.
                if (current.hold()) return current else continue
            }
            val made = LinuxTlsContext(config, locations, files)
            // The TLS library's own paths are unknown here, so a change to them is too: one connection's.
            if (made.trustStore !is TrustStoreUsed.CaFile) return made
            made.hold()
            val kept = now.filterValues { it.files == files }
            if (shared.compareAndSet(now, kept + (checks to made))) {
                now.forEach { (key, context) -> if (key !in kept) context.release() }
                return made
            }
            made.release()
            made.release()
        }
    }

    companion object {
        /** This process's. */
        val Process = LinuxTlsContexts()
    }
}

/** Which CA files and directories were there, and since when: rewriting, replacing, adding or removing one changes it. */
internal class CaFilesAsOf(
    locations: List<CaLocation>,
) {
    private val marks = ArrayList<Long>(locations.size * 2 * 4)

    init {
        memScoped {
            val found = alloc<stat>()
            for (location in locations) {
                for (path in arrayOf(location.file, location.directory)) {
                    if (stat(path, found.ptr) != 0) {
                        marks += -1L
                    } else {
                        marks += found.st_dev.toLong()
                        marks += found.st_ino.toLong()
                        marks += found.st_ctim.tv_sec
                        marks += found.st_ctim.tv_nsec
                    }
                }
            }
        }
    }

    override fun equals(other: Any?): Boolean = other is CaFilesAsOf && marks == other.marks

    override fun hashCode(): Int = marks.hashCode()
}

/** A client `SSL_CTX` trusting the system's CA certificates, with the sessions made under it. Freed by its last holder; the maker is one. */
internal class LinuxTlsContext(
    config: TlsConfig,
    locations: List<CaLocation>,
    /** Taken before the files were read, so a change while reading is seen. */
    val files: CaFilesAsOf,
) {
    val pointer: CPointer<SSL_CTX> =
        SSL_CTX_new(TLS_client_method() ?: throw SSLProtocolException("Failed to get TLS method"))
            ?: throw SSLProtocolException("Failed to create SSL context")

    /** Reported when a chain is refused. */
    val trustStore: TrustStoreUsed =
        try {
            loadTrust(locations)
        } catch (e: Throwable) {
            SSL_CTX_free(pointer)
            throw e
        }

    val sessions = TlsSessions<CPointer<SSL_SESSION>> { SSL_SESSION_free(it) }

    private val holders = AtomicInt(1)

    init {
        ssl_ctx_set_verify_peer(pointer, if (config.verifyCertificates && !config.allowSelfSigned) 1 else 0)
        SSL_CTX_set_session_cache_mode(pointer, SSL_SESS_CACHE_CLIENT)
        SSL_CTX_sess_set_new_cb(pointer, staticCFunction(::sessionMade))
    }

    /** From the first location this distribution has, then the TLS library's default paths. */
    private fun loadTrust(locations: List<CaLocation>): TrustStoreUsed {
        for (location in locations) {
            if (SSL_CTX_load_verify_locations(pointer, location.file, location.directory) == 1) {
                return TrustStoreUsed.CaFile(location.file, location.directory, ssl_ctx_root_count(pointer))
            }
        }
        if (SSL_CTX_set_default_verify_paths(pointer) == 1) return TrustStoreUsed.DefaultPaths(ssl_ctx_root_count(pointer))
        throw SSLProtocolException("Failed to load CA certificates. Tried: ${locations.joinToString { it.file }}, and default paths")
    }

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
        sessions.clear()
        SSL_CTX_free(pointer)
    }
}

/** One connection's part in resuming sessions with [peer]: it offers one, and keeps those it is given. Holds [context]. */
internal class LinuxTlsSession(
    val context: LinuxTlsContext,
    private val peer: TlsPeer,
) {
    private val self = StableRef.create(this)

    /** Before the handshake: offers [peer]'s session, if there is one. */
    fun resumeOn(ssl: CPointer<SSL>) {
        SSL_set_ex_data(ssl, APP_DATA, self.asCPointer())
        context.sessions.take(peer) {
            SSL_set_session(ssl, it) // takes a reference of its own
            SSL_SESSION_free(it)
        }
    }

    /** A resumed TLS 1.2 connection is given no new session: the one it resumed may be resumed again. */
    fun handshakeDone(ssl: CPointer<SSL>) {
        if (SSL_session_reused(ssl) != 1) return
        val session = SSL_get1_session(ssl) ?: return
        if (SSL_SESSION_should_be_single_use(session) == 0) keep(session) else SSL_SESSION_free(session)
    }

    fun keep(session: CPointer<SSL_SESSION>) = context.sessions.keep(peer, session)

    /** Once the connection's `SSL` is freed. */
    fun release() {
        self.dispose()
        context.release()
    }
}

/** The index of an `SSL`'s application data (`SSL_set_app_data`, a macro). */
private const val APP_DATA = 0

/** The TLS library's: [ssl]'s server made [session] resumable. 1: the reference is kept. */
private fun sessionMade(
    ssl: CPointer<SSL>?,
    session: CPointer<SSL_SESSION>?,
): Int {
    SSL_get_ex_data(ssl, APP_DATA)!!.asStableRef<LinuxTlsSession>().get().keep(session!!)
    return 1
}
