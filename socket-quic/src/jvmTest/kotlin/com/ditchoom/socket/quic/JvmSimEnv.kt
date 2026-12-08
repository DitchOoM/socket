package com.ditchoom.socket.quic

import com.ditchoom.socket.quic.sim.QuicheEntropy
import com.ditchoom.socket.quic.sim.QuicheRandomPin
import com.ditchoom.socket.quic.sim.QuicheSimLibrary
import com.ditchoom.socket.udp.SocketAddressCodec
import com.ditchoom.socket.udp.hostOsSockAddrLayout

/**
 * The JVM's [MigrationSimEnv]: the loaded `libquiche_sim` binding (JNI or FFM, per
 * `-PquicheJvmBackend`), the certificate fixtures off the test classpath, the running host OS's
 * `sockaddr` layout, and quiche's draws seeded through [SeededQuicheApi]. Its tests run in `jvmSimTest`.
 *
 * Shared by every JVM sim test so the classpath probe lives in one place — the Kotlin/Native members
 * find their fixtures by filesystem instead, which is the whole reason this is not in the sim itself.
 */
internal fun jvmMigrationSimEnv(): MigrationSimEnv =
    MigrationSimEnv(
        api = loadQuicheApi(),
        certChainPath = jvmSimCertPath("cert.crt"),
        privKeyPath = jvmSimCertPath("cert.key"),
        codec = SocketAddressCodec(hostOsSockAddrLayout()),
        draws = jvmSimDraws(),
    )

/**
 * quiche's own draws from the sim's seed, through the simulation library's pin. The binding is loaded first:
 * the pin library links the library it loaded.
 */
internal fun jvmSimRandomPin(): QuicheRandomPin {
    loadQuicheApi()
    return QuicheSimLibrary.randomPin()
}

/** The pin is asked for when a simulated connection is built, so an env that only lends its binding needs none. */
private fun jvmSimDraws(): SimDraws =
    SimDraws.Seeded { api, seed, role ->
        val pin = jvmSimRandomPin()
        SeededQuicheApi(api, { QuicheEntropy.Seeded(seed, pin) }, role)
    }

private fun jvmSimCertPath(name: String): String {
    val url =
        MigrationSimEnv::class.java.classLoader.getResource("certs/$name")
            ?: error("Test cert not found: certs/$name")
    return java.io.File(url.toURI()).absolutePath
}
