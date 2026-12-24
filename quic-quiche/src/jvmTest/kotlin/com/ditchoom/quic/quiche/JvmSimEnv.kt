package com.ditchoom.quic.quiche

import com.ditchoom.quic.quiche.sim.QuicheEntropy
import com.ditchoom.quic.quiche.sim.QuicheRandomPin
import com.ditchoom.quic.quiche.sim.QuicheSimLibrary
import com.ditchoom.quic.quiche.sim.QuicheSkip
import com.ditchoom.quic.quiche.tape.TapeBook
import com.ditchoom.quic.quiche.tape.TapeMode
import com.ditchoom.udp.SocketAddressCodec
import com.ditchoom.udp.hostOsSockAddrLayout

/**
 * The JVM's [MigrationSimEnv]: the loaded `libquiche_sim` binding (JNI or FFM, per
 * `-PquicheJvmBackend`), the certificate fixtures off the test classpath, the running host OS's
 * `sockaddr` layout, and quiche's draws seeded through [SeededQuicheApi]. Its tests run in `jvmSimTest`.
 *
 * [skips] are quiche's own unless a test says otherwise: only the simulation library can be told them ([jvmSimSkips]), and a
 * replay without them follows the same course with acknowledgements of other lengths.
 *
 * Shared by every JVM sim test so the classpath probe lives in one place — the Kotlin/Native members
 * find their fixtures by filesystem instead, which is the whole reason this is not in the sim itself.
 */
internal fun jvmMigrationSimEnv(skips: SkipTeller = SkipTeller {}): MigrationSimEnv =
    MigrationSimEnv(
        api = loadQuicheApi(),
        certChainPath = jvmSimCertPath("cert.crt"),
        privKeyPath = jvmSimCertPath("cert.key"),
        codec = SocketAddressCodec(hostOsSockAddrLayout()),
        draws = jvmSimDraws(),
        skips = skips,
    )

/** Skips packet numbers where a recording says, through the simulation library's pin: for the tests of `jvmSimTest`. */
internal fun jvmSimSkips(): SkipTeller {
    loadQuicheApi()
    val pin = QuicheSimLibrary.skipPin()
    return SkipTeller { next ->
        when (next) {
            PacketNumber.AsDrawn -> pin.tellSkip(QuicheSkip.Drawn)
            PacketNumber.Kept -> pin.tellSkip(QuicheSkip.Kept)
            PacketNumber.Skipped -> pin.tellSkip(QuicheSkip.Skipped)
        }
    }
}

/**
 * quiche's own draws from the sim's seed, through the simulation library's pin. The binding is loaded first:
 * the pin library links the library it loaded.
 */
internal fun jvmSimRandomPin(): QuicheRandomPin =
    when (TapeBook.mode) {
        TapeMode.Off, TapeMode.Record -> {
            loadQuicheApi()
            QuicheSimLibrary.randomPin()
        }
        is TapeMode.Replay -> NothingDrawn
    }

/** A replay's core is answered from a tape: quiche draws nothing, and the library that could be pinned need not be the one loaded. */
private object NothingDrawn : QuicheRandomPin {
    override fun setThreadRandomState(state: Long) = Unit

    override fun clearThreadRandomState() = Unit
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
