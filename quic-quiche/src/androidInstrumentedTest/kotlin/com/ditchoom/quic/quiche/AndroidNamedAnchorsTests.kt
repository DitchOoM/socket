package com.ditchoom.quic.quiche

import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ditchoom.udp.SocketAddressCodec
import com.ditchoom.udp.hostOsSockAddrLayout
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest

/** [NamedAnchorsTestSuite] on Android, whose process sets its own environment and puts it back. */
@RunWith(AndroidJUnit4::class)
class AndroidNamedAnchorsTests : NamedAnchorsTestSuite() {
    private val folder = Files.createTempDirectory("named-anchors").toFile()

    override val env =
        MigrationSimEnv(
            api = loadQuicheApi(),
            certChainPath = AndroidTestCerts.path("cert.crt"),
            privKeyPath = AndroidTestCerts.path("cert.key"),
            codec = SocketAddressCodec(hostOsSockAddrLayout()),
            draws = SimDraws.Unseedable,
        )

    override fun fileWith(
        name: String,
        text: String,
    ): String = File(folder, name).apply { writeText(text) }.path

    override fun whileTheDefaultFileVouchesForTheOther(block: () -> Unit) {
        val before = Os.getenv(VARIABLE)
        Os.setenv(VARIABLE, other.chain, true)
        try {
            block()
        } finally {
            if (before == null) Os.unsetenv(VARIABLE) else Os.setenv(VARIABLE, before, true)
        }
    }

    @AfterTest
    fun deleteFiles() {
        folder.deleteRecursively()
    }

    private companion object {
        const val VARIABLE = "SSL_CERT_FILE"
    }
}
