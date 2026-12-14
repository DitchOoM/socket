package com.ditchoom.quic.quiche.replay

import com.ditchoom.quic.quiche.AppleTestCerts
import com.ditchoom.quic.quiche.CinteropQuicheApi
import com.ditchoom.quic.quiche.MigrationSimEnv
import com.ditchoom.quic.quiche.NativeTestFiles
import com.ditchoom.quic.quiche.SimDraws
import com.ditchoom.udp.SocketAddressCodec
import com.ditchoom.udp.appleSockAddrLayout
import platform.posix.F_OK
import platform.posix.access

/**
 * macOS K/Native member of [KeptRecordingReplayTestSuite], against Apple's quiche cinterop build. The recordings are
 * read where the module keeps them, from the module directory or from the repository root, as a macOS test runs in
 * either; an iOS simulator's sandbox reaches neither.
 */
class MacosKeptRecordingReplayTests : KeptRecordingReplayTestSuite() {
    override fun simEnv(): MigrationSimEnv =
        MigrationSimEnv(
            api = CinteropQuicheApi,
            certChainPath = AppleTestCerts.tlsConfig.certChainPath,
            privKeyPath = AppleTestCerts.tlsConfig.privKeyPath,
            codec = SocketAddressCodec(appleSockAddrLayout),
            draws = SimDraws.Unseedable,
        )

    override fun keptRecording(name: String): String {
        val places = listOf(RECORDINGS, "quic-quiche/$RECORDINGS").map { "$it/$name" }
        val found = places.firstOrNull { access(it, F_OK) == 0 } ?: throw AssertionError("no kept recording $name at $places")
        return NativeTestFiles.readText(found)
    }

    private companion object {
        const val RECORDINGS = "src/jvmTest/resources/replay-recordings"
    }
}
