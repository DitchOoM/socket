@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import com.ditchoom.file.path.FilePath
import com.ditchoom.tcp.linux.SSL
import com.ditchoom.tcp.linux.SSL_CTX
import com.ditchoom.tcp.linux.SSL_CTX_free
import com.ditchoom.tcp.linux.SSL_CTX_new
import com.ditchoom.tcp.linux.SSL_CTX_sess_set_new_cb
import com.ditchoom.tcp.linux.SSL_CTX_set_mode
import com.ditchoom.tcp.linux.SSL_CTX_set_session_cache_mode
import com.ditchoom.tcp.linux.SSL_MODE_ACCEPT_MOVING_WRITE_BUFFER
import com.ditchoom.tcp.linux.SSL_SESSION
import com.ditchoom.tcp.linux.SSL_SESSION_free
import com.ditchoom.tcp.linux.SSL_SESSION_should_be_single_use
import com.ditchoom.tcp.linux.SSL_SESS_CACHE_CLIENT
import com.ditchoom.tcp.linux.SSL_get1_session
import com.ditchoom.tcp.linux.SSL_get_ex_data
import com.ditchoom.tcp.linux.SSL_session_reused
import com.ditchoom.tcp.linux.SSL_set_ex_data
import com.ditchoom.tcp.linux.SSL_set_session
import com.ditchoom.tcp.linux.TLS_client_method
import com.ditchoom.tcp.linux.ssl_ctx_judge_server
import com.ditchoom.tcp.linux.ssl_ctx_set_min_version
import com.ditchoom.tcp.linux.ssl_ctx_set_verify_peer
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsSetupStep
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import platform.posix.R_OK
import platform.posix.access
import platform.posix.getenv
import platform.posix.stat
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Clock

/** One CA file and the hashed directory beside it, as a distribution lays them out. */
internal class CaLocation(
    val file: String,
    val directory: String,
) {
    /** These roots in use, [roots] of them read from [file]. */
    fun used(roots: Int): TrustStoreUsed =
        FilePath.of(file).fold(
            { file -> FilePath.of(directory).fold({ TrustStoreUsed.CaFile(file, it, roots) }, { TrustStoreUsed.NotReported }) },
            { TrustStoreUsed.NotReported },
        )
}

/** Debian/Ubuntu, RHEL/Fedora/CentOS, OpenSUSE, Alpine/Arch. */
internal val CA_LOCATIONS =
    listOf(
        CaLocation("/etc/ssl/certs/ca-certificates.crt", "/etc/ssl/certs"),
        CaLocation("/etc/pki/tls/certs/ca-bundle.crt", "/etc/pki/tls/certs"),
        CaLocation("/etc/ssl/ca-bundle.pem", "/etc/ssl/certs"),
        CaLocation("/etc/ssl/cert.pem", "/etc/ssl/certs"),
    )

/**
 * Where a client looks for roots: the files `SSL_CERT_FILE` and `SSL_CERT_DIR` name, as the openssl CLI, libcurl and Python
 * do, then the distribution's own ([CA_LOCATIONS]). `SSL_CERT_FILE` counts when it is readable and goes first; `SSL_CERT_DIR`
 * replaces each location's hashed directory. Read once, when the process's contexts are made.
 */
internal fun caLocationsFromEnvironment(): List<CaLocation> {
    val file = getenv("SSL_CERT_FILE")?.toKString()?.takeIf { it.isNotEmpty() && access(it, R_OK) == 0 }
    val directory = getenv("SSL_CERT_DIR")?.toKString()?.takeIf { it.isNotEmpty() }
    val system = CA_LOCATIONS.map { CaLocation(it.file, directory ?: it.directory) }
    return if (file == null) system else listOf(CaLocation(file, directory ?: file.substringBeforeLast('/', "/"))) + system
}

/**
 * The contexts client connections share: one for each check, with the sessions made under it, so a session is only ever offered where the whole
 * check is equal. Changed CA files drop the contexts that asked them. The [MOST] used last are kept, so that an app with a new check for every
 * connect fills no memory; a check that asks a verifier has a context for each connection, which resumes nothing. Lock-free.
 */
internal class LinuxTlsContexts(
    private val locations: List<CaLocation> = caLocationsFromEnvironment(),
    /** What tells the date a server's certificate is held to, where we do it and not the TLS library. */
    private val calendar: Clock = TransportConfig.Default.clocks.wall,
) {
    private class Shared(
        /** Held by this. */
        val system: SystemRoots,
        /** Held by this; the one used last is first. */
        val contexts: List<LinuxTlsContext>,
    )

    private val shared = AtomicReference(Shared(SystemRoots.NotAsked, emptyList()))

    /** The context for a connection with [config], which releases it when done. */
    fun of(config: TlsConfig): LinuxTlsContext {
        val checks = config.withApplicationProtocols(emptyList())
        val system = if (LinuxRoots.askTheSystem(checks.certificateCheck)) systemRoots() else SystemRoots.NotAsked
        try {
            if (!sharedByConnections(checks.certificateCheck, system)) return made(checks, system)
            while (true) {
                val now = shared.load()
                val current = now.contexts.firstOrNull { it.checks == checks && it.roots.askTheSameSystem(system) }
                // Not held: it was dropped since, and the list no longer has it.
                if (current != null && !current.hold()) continue
                if (current != null && current === now.contexts.first()) return current
                val used = current ?: made(checks, system).also { it.hold().let { } }
                val kept = (listOf(used) + now.contexts.filterNot { it.checks == checks }).take(MOST)
                if (shared.compareAndSet(now, Shared(now.system, kept))) {
                    now.contexts.forEach { if (it !in kept) it.release() }
                    return used
                }
                used.release()
                if (current == null) used.release()
            }
        } finally {
            if (system is SystemRoots.Read) system.release()
        }
    }

    private fun sharedByConnections(
        check: CertificateCheck,
        system: SystemRoots,
    ): Boolean = check.verifiersToAsk().isEmpty() && (system !is SystemRoots.Read || canBeCompared(system))

    private fun canBeCompared(system: SystemRoots.Read) = system.used is TrustStoreUsed.CaFile

    /** A context over [system], which it holds apart from its caller. */
    private fun made(
        checks: TlsConfig,
        system: SystemRoots,
    ): LinuxTlsContext {
        if (system is SystemRoots.Read) system.hold().let { } // never too late: the caller holds it
        return try {
            LinuxTlsContext(checks, LinuxRoots.of(checks.certificateCheck, system), calendar)
        } catch (e: Throwable) {
            if (system is SystemRoots.Read) system.release()
            throw e
        }
    }

    /** The system's roots as they stand now, which the caller releases when done. */
    private fun systemRoots(): SystemRoots.Read {
        while (true) {
            val now = shared.load()
            val files = CaFilesAsOf(locations)
            val current = now.system
            if (current is SystemRoots.Read && current.files == files) {
                if (current.hold()) return current else continue
            }
            val read = SystemRoots.Read(locations, files)
            if (!canBeCompared(read)) return read
            read.hold().let { }
            val (over, kept) = now.contexts.partition { LinuxRoots.askTheSystem(it.checks.certificateCheck) }
            if (shared.compareAndSet(now, Shared(read, kept))) {
                over.forEach { it.release() }
                if (current is SystemRoots.Read) current.release()
                return read
            }
            read.release()
            read.release()
        }
    }

    companion object {
        /** How many checks have a context, and so sessions to resume, at a time: as on the JVM. */
        const val MOST = 16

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

/** A client `SSL_CTX` for connections with equal [checks] over [roots], with the sessions made under it. */
internal class LinuxTlsContext(
    val checks: TlsConfig,
    /** Freed with this. */
    val roots: LinuxRoots,
    calendar: Clock,
) : SharedByHolders() {
    val server = LinuxServerCheck(checks.certificateCheck, roots, calendar)

    val sessions = TlsSessions<CPointer<SSL_SESSION>> { SSL_SESSION_free(it) }

    val pointer: CPointer<SSL_CTX> = readied()

    private fun readied(): CPointer<SSL_CTX> {
        try {
            val method = TLS_client_method() ?: throw TransportException(TlsFault.SetupFailed(TlsSetupStep.ClientMethod))
            val context = SSL_CTX_new(method) ?: throw TransportException(TlsFault.SetupFailed(TlsSetupStep.Context))
            try {
                // RFC 8996: TLS 1.2 is the lowest version, said here and not left to the library. A library that refuses it is not used.
                if (ssl_ctx_set_min_version(context, clientMinimumTlsVersion.minor) != 1) {
                    throw TransportException(TlsFault.SetupFailed(TlsSetupStep.MinimumVersion))
                }
                // A write that waits may go on from a copy of its bytes.
                SSL_CTX_set_mode(context, SSL_MODE_ACCEPT_MOVING_WRITE_BUFFER.convert()).let { }
                if (!checksTheChain(checks.certificateCheck)) {
                    ssl_ctx_set_verify_peer(context, 0)
                } else if (ssl_ctx_judge_server(context) != 1) {
                    throw TransportException(TlsFault.SetupFailed(TlsSetupStep.Context))
                }
                if (checks.certificateCheck.verifiersToAsk().isEmpty()) {
                    SSL_CTX_set_session_cache_mode(context, SSL_SESS_CACHE_CLIENT)
                    SSL_CTX_sess_set_new_cb(context, staticCFunction(::sessionMade))
                }
                return context
            } catch (e: Throwable) {
                SSL_CTX_free(context)
                throw e
            }
        } catch (e: Throwable) {
            roots.free()
            throw e
        }
    }

    override fun free() {
        sessions.clear()
        SSL_CTX_free(pointer)
        roots.free()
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
            if (context.server.stillAccepts(it)) SSL_set_session(ssl, it) // takes a reference of its own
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
