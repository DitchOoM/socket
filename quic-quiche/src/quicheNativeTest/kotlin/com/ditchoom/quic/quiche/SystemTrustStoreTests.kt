package com.ditchoom.quic.quiche

import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.NoTrustAnchorsException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** Which of a host's CA certificates a client that names none is given, from what the host holds and its environment names. */
class SystemTrustStoreTests {
    private val named = RootPlaces(listOf("/named.pem"), listOf("/named"))
    private val system = RootPlaces(listOf("/a/bundle.crt", "/b/bundle.crt"), listOf("/a/certs", "/b/certs"))

    /** A host whose files and directories with certificates are [held]. */
    private class Host(
        vararg val held: String,
    ) : RootsLoader {
        val loaded = mutableListOf<String>()

        override fun file(path: String): Boolean = load(path)

        override fun directory(path: String): Boolean = load(path)

        private fun load(path: String): Boolean = (path in held).also { if (it) loaded += path }
    }

    private fun loadedOf(vararg held: String): List<String> {
        val host = Host(*held)
        assertIs<SystemRoots.Loaded>(host.loadRoots(named, system))
        return host.loaded
    }

    @Test
    fun theFirstBundleFileWithCertificatesIsTheSystems() {
        assertEquals(listOf("/a/bundle.crt"), loadedOf("/b/bundle.crt", "/a/bundle.crt", "/a/certs"))
        assertEquals(listOf("/b/bundle.crt"), loadedOf("/b/bundle.crt"))
    }

    @Test
    fun withNoBundleFileTheFirstDirectoryWithCertificatesIsTheSystems() {
        assertEquals(listOf("/a/certs"), loadedOf("/b/certs", "/a/certs"))
    }

    @Test
    fun whatTheEnvironmentNamesIsLoadedBesideTheSystems() {
        assertEquals(listOf("/named.pem", "/named", "/a/bundle.crt"), loadedOf("/named.pem", "/named", "/a/bundle.crt"))
        assertEquals(listOf("/named"), loadedOf("/named"))
    }

    @Test
    fun aPlaceBothNameIsLoadedOnce() {
        val host = Host("/a/bundle.crt")
        assertIs<SystemRoots.Loaded>(host.loadRoots(RootPlaces(listOf("/a/bundle.crt"), emptyList()), system))
        assertEquals(listOf("/a/bundle.crt"), host.loaded)
    }

    @Test
    fun aHostWithNoneSaysWhereItWasLookedFor() {
        val none = assertIs<SystemRoots.None>(Host().loadRoots(named, system))
        assertEquals(named.files + named.directories + system.files + system.directories, none.searched)
    }

    @Test
    fun aVariableReplacesItsDefaultPathAndAnEmptyOneNamesNothing() {
        fun places(vararg variables: kotlin.Pair<String, String>) = rootPlacesOf(mapOf(*variables)::get).let { it.files to it.directories }
        assertEquals(listOf("/etc/ssl/cert.pem") to listOf("/etc/ssl/certs"), places())
        assertEquals(listOf("/etc/ssl/cert.pem") to listOf("/etc/ssl/certs"), places("SSL_CERT_FILE" to "", "SSL_CERT_DIR" to ""))
        assertEquals(listOf("/f.pem") to listOf("/d", "/e"), places("SSL_CERT_FILE" to "/f.pem", "SSL_CERT_DIR" to "/d:/e"))
    }

    /** An empty file, a file that is no certificate and a directory without hashed names hold nothing, and quiche is asked. */
    @Test
    fun aHostWhoseFilesHoldNoCertificateIsRefused() {
        val folder = NativeTestFiles.newDirectory("no-roots")
        NativeTestFiles.writeText("$folder/empty.pem", "")
        NativeTestFiles.writeText("$folder/words.pem", "no certificate")
        val api = CinteropQuicheApi
        val config = api.configNew(1)
        try {
            withEnvironment(mapOf("SSL_CERT_FILE" to "$folder/empty.pem", "SSL_CERT_DIR" to folder)) {
                val places = RootPlaces(listOf("$folder/words.pem", "$folder/absent.pem"), listOf(folder, "$folder/absent"))
                val refusal = assertFailsWith<NoTrustAnchorsException> { loadSystemRoots(api, config, leakedMemory(), places) }
                assertEquals(
                    listOf("$folder/empty.pem", folder, "$folder/words.pem", "$folder/absent.pem", "$folder/absent"),
                    refusal.searched,
                )
            }
        } finally {
            api.configFree(config)
        }
    }
}
