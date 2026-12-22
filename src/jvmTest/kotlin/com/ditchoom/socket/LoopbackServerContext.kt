package com.ditchoom.socket

import java.io.File
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

private const val PASSWORD = "loopback"

/** A TLS server's context with a self-signed certificate for 127.0.0.1, whose key store file is made in [dir]. */
internal fun loopbackServerContext(dir: File): SSLContext {
    val keyStoreFile = File(dir, "server.p12")
    val keytool = File(System.getProperty("java.home"), "bin/keytool").path
    val process =
        ProcessBuilder(
            keytool,
            "-genkeypair",
            "-alias",
            "server",
            "-keyalg",
            "EC",
            "-groupname",
            "secp256r1",
            "-dname",
            "CN=127.0.0.1",
            "-validity",
            "1",
            "-storetype",
            "PKCS12",
            "-keystore",
            keyStoreFile.path,
            "-storepass",
            PASSWORD,
            "-keypass",
            PASSWORD,
        ).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    check(process.waitFor() == 0) { "keytool failed: $output" }
    val keyStore = KeyStore.getInstance("PKCS12")
    keyStoreFile.inputStream().use { keyStore.load(it, PASSWORD.toCharArray()) }
    val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
    keyManagers.init(keyStore, PASSWORD.toCharArray())
    return SSLContext.getInstance("TLS").apply { init(keyManagers.keyManagers, null, null) }
}
