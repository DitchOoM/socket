package com.ditchoom.quic.quiche

import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.NoTrustAnchorsException
import com.ditchoom.transport.tls.TrustedRoots
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** [NamedAnchorsTestSuite] on the JVM's binding, FFM or JNI. A JVM cannot set its own environment: the build gives this task's workers the file. */
class JvmNamedAnchorsTests : NamedAnchorsTestSuite() {
    private val folder = Files.createTempDirectory("named-anchors").toFile()

    override val env = jvmMigrationSimEnv()

    override fun fileWith(
        name: String,
        text: String,
    ): String = File(folder, name).apply { writeText(text) }.path

    override fun whileTheDefaultFileVouchesForTheOther(block: () -> Unit) {
        val file = checkNotNull(System.getenv("SSL_CERT_FILE")) { "the build sets SSL_CERT_FILE for the tests of this module" }
        assertContains(File(file).readText().trimmedLines(), TrustTestMaterial.OTHER_CERT.trimmedLines())
        block()
    }

    @AfterTest
    fun deleteFiles() {
        folder.deleteRecursively()
    }

    /** The JVM's default is its trust store alone. */
    @Test
    fun aClientThatNamesNoneTrustsTheJvmsStoreAndNoFile() =
        whileTheDefaultFileVouchesForTheOther {
            assertEquals(Seen.Refused(UNKNOWN_CA), handshake(options, serverIs = other).client)
        }

    @Test
    fun aTrustStoreThatHoldsNothingIsRefusedAndNamed() {
        val empty = File(folder, "empty.p12")
        KeyStore.getInstance("PKCS12").run {
            load(null, null)
            empty.outputStream().use { store(it, "changeit".toCharArray()) }
        }
        val garbage = fileWith("garbage", "no key store")
        for (store in listOf(empty.path, garbage)) {
            val before = System.getProperty(TRUST_STORE)
            System.setProperty(TRUST_STORE, store)
            val config = env.api.configNew(1)
            try {
                val refusal = assertFailsWith<NoTrustAnchorsException> { giveRoots(env.api, config, TrustedRoots.System, leakedMemory()) }
                assertEquals(store, refusal.searched.first())
            } finally {
                env.api.configFree(config)
                if (before == null) System.clearProperty(TRUST_STORE) else System.setProperty(TRUST_STORE, before)
            }
        }
    }

    private fun String.trimmedLines(): String = lines().joinToString("\n") { it.trim() }

    private companion object {
        const val TRUST_STORE = "javax.net.ssl.trustStore"
    }
}
