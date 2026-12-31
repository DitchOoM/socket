package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.getOrElse
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.TlsIdentity
import com.ditchoom.transport.tls.TrustedRoots
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.test.fail

/**
 * A key pair and self-signed certificate for `localhost` / `127.0.0.1`, made at test time by the JDK's own `keytool` in a
 * temporary directory that is deleted at once; nothing reaches a host trust store or the repository.
 */
internal class TestKeys private constructor(
    val store: KeyStore,
    val certificate: X509Certificate,
    val key: PrivateKey,
    val pkcs12: ByteArray,
) {
    val certificatePem: String get() = pem("CERTIFICATE", certificate.encoded)

    /** The leaf then the rest of its chain in the store, as PEM. */
    val chainPem: String
        get() {
            val alias = store.aliases().toList().first { store.isKeyEntry(it) }
            return store.getCertificateChain(alias).joinToString("") { pem("CERTIFICATE", it.encoded) }
        }
    val keyPem: String get() = pem("PRIVATE KEY", key.encoded)

    fun pemIdentity(): TlsIdentity = TlsIdentity.Pem(buffer(chainPem.encodeToByteArray()), buffer(keyPem.encodeToByteArray()))

    fun pkcs12Identity(password: String = PASSWORD): TlsIdentity = TlsIdentity.Pkcs12(buffer(pkcs12), password.toCharArray())

    /** A server asking for this key's certificate as its client's, and trusting only it. */
    fun trustedAsClient(required: Boolean): ClientAuth {
        val trust = TrustedRoots.only(buffer(certificatePem.encodeToByteArray())).getOrElse { fail("$it") }
        return if (required) ClientAuth.Required(trust) else ClientAuth.Optional(trust)
    }

    /** A JSSE key store holding this identity, for a JSSE peer. */
    fun keyStore(): KeyStore = store

    companion object {
        const val PASSWORD = "changeit"

        /** Made with `keytool -genkeypair`; [notBefore] as `yyyy/MM/dd HH:mm:ss` when the certificate must start in the past. */
        fun generate(
            alias: String = "test",
            names: String = "dns:localhost,ip:127.0.0.1",
            notBefore: String? = null,
            validityDays: Int = 30,
        ): TestKeys {
            val dir = Files.createTempDirectory("server-tls-keys").toFile()
            try {
                val file = File(dir, "store.p12")
                val keytool = File(System.getProperty("java.home"), "bin/keytool").path
                val command =
                    buildList {
                        add(keytool)
                        addAll(listOf("-genkeypair", "-alias", alias, "-keyalg", "EC", "-groupname", "secp256r1"))
                        addAll(
                            listOf(
                                "-dname",
                                "CN=localhost",
                                "-ext",
                                "san=$names",
                                "-ext",
                                "bc=ca:true",
                                "-validity",
                                validityDays.toString(),
                            ),
                        )
                        if (notBefore != null) addAll(listOf("-startdate", notBefore))
                        addAll(listOf("-keystore", file.path, "-storetype", "PKCS12", "-storepass", PASSWORD, "-keypass", PASSWORD))
                    }
                val process = ProcessBuilder(command).redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().readText()
                check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { "keytool failed: $output" }
                val bytes = file.readBytes()
                val store = KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, PASSWORD.toCharArray()) } }
                return TestKeys(
                    store,
                    store.getCertificate(alias) as X509Certificate,
                    store.getKey(alias, PASSWORD.toCharArray()) as PrivateKey,
                    bytes,
                )
            } finally {
                dir.deleteRecursively()
            }
        }

        /**
         * A leaf for `localhost` signed by a CA of its own, the leaf valid from [notBefore] for [validityDays]. The returned keys
         * are the leaf's, its chain `[leaf, ca]`; [TestKeys.certificate] of [ca] is what a client trusts.
         */
        fun issued(
            notBefore: String,
            validityDays: Int,
        ): Pair<TestKeys, TestKeys> {
            val dir = Files.createTempDirectory("server-tls-ca").toFile()
            try {
                val keytool = File(System.getProperty("java.home"), "bin/keytool").path
                val store = File(dir, "store.p12").path
                val common = listOf("-keystore", store, "-storetype", "PKCS12", "-storepass", PASSWORD, "-keypass", PASSWORD)

                fun run(
                    vararg args: String,
                    input: ByteArray? = null,
                ): ByteArray {
                    val process = ProcessBuilder(listOf(keytool) + args).redirectErrorStream(false).start()
                    if (input != null) process.outputStream.use { it.write(input) } else process.outputStream.close()
                    val out = process.inputStream.readBytes()
                    check(
                        process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0,
                    ) { "keytool ${args.toList()} failed: ${String(out)}" }
                    return out
                }
                run(
                    "-genkeypair",
                    "-alias",
                    "ca",
                    "-keyalg",
                    "EC",
                    "-groupname",
                    "secp256r1",
                    "-dname",
                    "CN=Test CA",
                    "-ext",
                    "bc:c",
                    *common.toTypedArray(),
                )
                run(
                    "-genkeypair",
                    "-alias",
                    "leaf",
                    "-keyalg",
                    "EC",
                    "-groupname",
                    "secp256r1",
                    "-dname",
                    "CN=localhost",
                    *common.toTypedArray(),
                )
                val request = run("-certreq", "-alias", "leaf", *common.toTypedArray())
                val signed =
                    run(
                        "-gencert",
                        "-alias",
                        "ca",
                        "-ext",
                        "san=dns:localhost,ip:127.0.0.1",
                        "-startdate",
                        notBefore,
                        "-validity",
                        validityDays.toString(),
                        "-rfc",
                        *common.toTypedArray(),
                        input = request,
                    )
                val caPem = run("-exportcert", "-alias", "ca", "-rfc", *common.toTypedArray())
                val chain = File(dir, "chain.pem").apply { writeBytes(signed + caPem) }
                run("-importcert", "-alias", "leaf", "-file", chain.path, "-noprompt", *common.toTypedArray())
                val bytes = File(store).readBytes()
                val keyStore = KeyStore.getInstance("PKCS12").apply { File(store).inputStream().use { load(it, PASSWORD.toCharArray()) } }
                val leafKey = keyStore.getKey("leaf", PASSWORD.toCharArray()) as PrivateKey
                val leafStore =
                    KeyStore.getInstance("PKCS12").apply {
                        load(null, null)
                        setKeyEntry("leaf", leafKey, PASSWORD.toCharArray(), keyStore.getCertificateChain("leaf"))
                    }
                val leaf = TestKeys(leafStore, keyStore.getCertificate("leaf") as X509Certificate, leafKey, bytes)
                val caStore = KeyStore.getInstance("PKCS12").apply { load(null, null) }
                val ca = keyStore.getCertificate("ca") as X509Certificate
                caStore.setCertificateEntry("ca", ca)
                return leaf to TestKeys(caStore, ca, keyStore.getKey("ca", PASSWORD.toCharArray()) as PrivateKey, bytes)
            } finally {
                dir.deleteRecursively()
            }
        }

        fun buffer(bytes: ByteArray): ReadBuffer = BufferFactory.Default.wrap(bytes)

        private fun pem(
            label: String,
            der: ByteArray,
        ): String =
            "-----BEGIN $label-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der) + "\n-----END $label-----\n"
    }
}
