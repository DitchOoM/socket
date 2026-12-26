@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.quic.NoTrustAnchorsException
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.pointed
import kotlinx.cinterop.toKString
import platform.posix.closedir
import platform.posix.getenv
import platform.posix.opendir
import platform.posix.readdir

/** CA certificates on a host: PEM [files] of many, and [directories] of one a file, named by hash (`c_rehash` layout). */
internal class RootPlaces(
    val files: List<String>,
    val directories: List<String>,
)

/** Loads the CA certificates of one place as anchors, and says whether there were any. */
internal interface RootsLoader {
    fun file(path: String): Boolean

    fun directory(path: String): Boolean
}

/** What [loadRoots] came to. */
internal sealed interface SystemRoots {
    data object Loaded : SystemRoots

    /** No place held a certificate; [searched] are the places looked at. */
    class None(
        val searched: List<String>,
    ) : SystemRoots
}

/**
 * What `SSL_CERT_FILE` and `SSL_CERT_DIR` (a `:`-separated list) name, each in place of the path TLS libraries look at by
 * default. An empty variable names nothing.
 */
internal fun rootPlacesOf(environment: (String) -> String?): RootPlaces =
    RootPlaces(
        listOf(environment("SSL_CERT_FILE")?.takeIf { it.isNotEmpty() } ?: "/etc/ssl/cert.pem"),
        environment("SSL_CERT_DIR")?.split(':')?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() } ?: listOf("/etc/ssl/certs"),
    )

/** Loads all of [named], and beside it the first file of [system] that holds certificates, else its first such directory. */
internal fun RootsLoader.loadRoots(
    named: RootPlaces,
    system: RootPlaces,
): SystemRoots {
    val loaded = named.files.filter(::file) + named.directories.filter(::directory)
    val ofSystem =
        system.files.firstOrNull { it in loaded || file(it) }
            ?: system.directories.firstOrNull { it in loaded || directory(it) }
    return if (loaded.isEmpty() && ofSystem == null) {
        SystemRoots.None((named.files + named.directories + system.files + system.directories).distinct())
    } else {
        SystemRoots.Loaded
    }
}

/**
 * Loads this host's default CA certificates into [config]: what the environment names and [system]'s. A host with none is
 * refused with [NoTrustAnchorsException]; the handshake never runs against an empty store.
 */
internal fun loadSystemRoots(
    api: QuicheApi,
    config: QuicheConfig,
    bufferFactory: BufferFactory,
    system: RootPlaces,
) {
    val loader =
        object : RootsLoader {
            override fun file(path: String): Boolean = loadAnchorFile(api, config, path, bufferFactory) == 0

            // BoringSSL takes any path as a directory and looks into it only in a handshake.
            override fun directory(path: String): Boolean =
                holdsHashedNames(path) && loadAnchorDirectory(api, config, path, bufferFactory) == 0
        }
    when (val roots = loader.loadRoots(rootPlacesOf { getenv(it)?.toKString() }, system)) {
        is SystemRoots.Loaded -> Unit
        is SystemRoots.None -> throw NoTrustAnchorsException(roots.searched)
    }
}

private val HASHED_NAME = Regex("[0-9a-f]{8}\\.[0-9]+")

/** Whether the directory at [path] can be read and has a certificate's hashed name in it. */
private fun holdsHashedNames(path: String): Boolean {
    val directory = opendir(path) ?: return false
    try {
        while (true) {
            val entry = readdir(directory) ?: return false
            if (HASHED_NAME.matches(entry.pointed.d_name.toKString())) return true
        }
    } finally {
        closedir(directory)
    }
}
