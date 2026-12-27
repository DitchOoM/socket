@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.fixtures.TESTCERTS_DIR_ENV
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.testshared.pathOf
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import platform.posix.F_OK
import platform.posix.access
import platform.posix.close
import platform.posix.fclose
import platform.posix.fdopen
import platform.posix.fflush
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.fread
import platform.posix.getenv
import platform.posix.mkstemp
import platform.posix.rename
import kotlin.reflect.KClass

/**
 * Shared cert resolution for this module's Apple K/Native suites — the Apple counterpart of
 * `AndroidTestCerts`, shared by the Apple suites.
 *
 * quiche loads its TLS chain + key from a **filesystem path**, so the resolution has two legs:
 *
 *  - **macOS K/N** runs with the repo/module dir as cwd, so the committed `testcerts/` files resolve
 *    directly and are used as-is.
 *  - **iOS/tvOS/watchOS simulators** run under `simctl spawn`, whose cwd has no `testcerts/`. Under
 *    Gradle the root build exports the module's `testcerts/` by absolute path ([TESTCERTS_DIR_ENV]),
 *    and every fixture resolves from there. A test binary run without that export (launched outside
 *    Gradle) gets the embedded PEM, materialized into the process's writable `TMPDIR`.
 *
 * The build-GENERATED fixtures ([requireGenerated]) have no such fallback and cannot have one — see
 * their section below.
 */
internal object AppleTestCerts {
    /**
     * Where a `testcerts/` fixture can be, in order: the absolute directory the root build exports as
     * [TESTCERTS_DIR_ENV] to every simulator test (a simulator's cwd is the device's data container,
     * booted or `--standalone`, but it reads host paths), then cwd-relative for macOS K/N (module dir,
     * or repo root).
     */
    private fun candidates(name: String): List<String> =
        buildList {
            getenv(TESTCERTS_DIR_ENV)?.toKString()?.takeIf { it.isNotEmpty() }?.let { add("$it/$name") }
            add("testcerts/$name")
            add("quic-quiche/testcerts/$name")
        }

    private fun findInTestCerts(name: String): String? = candidates(name).firstOrNull { access(it, F_OK) == 0 }

    /** Absolute-or-relative path to test cert [name], materializing it into TMPDIR when cwd has none. */
    fun path(name: String): String {
        findInTestCerts(name)?.let { return it }
        val pem = if (name.endsWith(".key")) TEST_KEY_PEM else TEST_CERT_PEM
        val dir = getenv("TMPDIR")?.toKString()?.trimEnd('/') ?: "/tmp"
        val path = "$dir/aqe-$name"
        materialize(path, pem)
        return path
    }

    /**
     * Put [text] at [path] so that no process can ever read a missing-then-partial file there.
     *
     * Concurrent test processes share `$TMPDIR/aqe-<name>`. A plain `fopen(path, "w")` truncates the file
     * the moment it opens, so a second process's reader (quiche loading the chain) could see it empty, or
     * half-written, or truncated again under it. Instead the text is written to a unique `mkstemp` sibling
     * and `rename`d over [path]: rename is atomic, so a reader sees the previous complete file or the new
     * complete one, and every writer writes the same content. The name stays fixed, so nothing accumulates.
     *
     * [whileWriting] runs after the sibling holds part of the text and before it is published; the
     * tests use it to look at [path] at the one moment a partial file would be visible.
     */
    internal fun materialize(
        path: String,
        text: String,
        whileWriting: () -> Unit = {},
    ) = memScoped {
        val template = "$path.XXXXXX"
        val sibling = allocArray<ByteVar>(template.length + 1)
        for (i in template.indices) sibling[i] = template[i].code.toByte()
        sibling[template.length] = 0
        val fd = mkstemp(sibling)
        check(fd >= 0) { "Cannot create temp cert beside $path" }
        val file =
            fdopen(fd, "w") ?: run {
                close(fd)
                error("Cannot write temp cert beside $path")
            }
        try {
            val half = text.length / 2
            fputs(text.substring(0, half), file)
            fflush(file)
            whileWriting()
            fputs(text.substring(half), file)
        } finally {
            fclose(file)
        }
        check(rename(sibling.toKString(), path) == 0) { "Cannot publish temp cert at $path" }
    }

    /** The committed `cert.crt` + `cert.key` identity every Apple quiche suite here uses. */
    val tlsConfig: QuicTlsConfig
        get() = QuicTlsConfig.of(pemIdentity(pathOf(path("cert.crt")), pathOf(path("cert.key"))))

    // --- build-GENERATED fixtures (localhost.*, pinned*) -------------------------------------------
    //
    // These are minted fresh by `generateLocalhostCert` / `generatePinnedW3cCerts` (both wired ahead of
    // every `(macos|ios)\w*Test` task), so — unlike cert.crt/cert.key — they can NOT be embedded as a
    // constant: a committed copy would carry a committed expiry, which is exactly what those tasks exist
    // to avoid. They are therefore resolvable only from a `testcerts/` directory on disk.
    //
    // Resolution is deliberately STRICT, with no PEM fallback. [path] above falls back to the embedded
    // quic.tech identity for anything that isn't a `.key`, which for a generated name would silently hand
    // the CA-pinning / hash-pinning suites the WRONG certificate and turn a wiring break into a confusing
    // assertion failure. [requireGenerated] fails loudly instead.
    //
    // They resolve through the same [candidates] as everything else, so a simulator reads them from the
    // exported directory.

    /** Thrown by [requireGenerated]; [skippingWhenSimulatorLacksFixtures] turns it into a skip on a simulator. */
    class MissingGeneratedFixture(
        val name: String,
        val tried: List<String>,
    ) : Exception(
            "Build-generated test fixture '$name' not found; tried $tried. It is minted by " +
                "generateLocalhostCert / generatePinnedW3cCerts, which every (macos|ios)*Test task " +
                "depends on — on macOS a miss means the task wiring broke, not that the fixture is optional.",
        )

    /** Path to a build-generated fixture; throws (never a silent substitute) when it isn't there. */
    fun requireGenerated(name: String): String = findInTestCerts(name) ?: throw MissingGeneratedFixture(name, candidates(name))

    /**
     * `wrapTestBody` body for a suite where only *some* tests need a build-generated fixture.
     *
     * Runs [block]; if it fails because a generated fixture is unreachable on a simulator, skip. Under
     * Gradle that cannot happen legitimately — the build exports [TESTCERTS_DIR_ENV] — so the Apple K/N
     * shards fail on this skip; it exists for a test binary launched without the export. On macOS K/N
     * (cwd = the repo/module dir) the exception propagates and the test fails loudly.
     *
     * Catching the fixture miss rather than pre-checking is what keeps the skip **precise**: only the
     * handful of tests that actually touch `localhost.*` / `pinned*` skip, while every
     * sibling test in the same suite still runs there for real. (A pre-check in `wrapTestBody` cannot
     * tell which test it is wrapping, so it would take all 16 of `QuicServerTestSuite` down with the two
     * CA-pinning ones.) Same shape as the JVM members' shared `skipOnMissingNativeLib` hook.
     *
     * The skip goes through [recordSkip] as [SkipReason.SimulatorLacksFixtures], named after [site], so the
     * CI skip inventory counts it and a lane that forbids that reason goes red.
     */
    suspend fun skippingWhenSimulatorLacksFixtures(
        site: KClass<*>,
        block: suspend () -> Unit,
    ) {
        try {
            block()
        } catch (e: MissingGeneratedFixture) {
            if (kotlin.native.Platform.osFamily == kotlin.native.OsFamily.MACOSX) throw e
            recordSkip(site, SkipReason.SimulatorLacksFixtures("missing '${e.name}'; tried ${e.tried}"))
        }
    }

    /** Read a (text) fixture file via posix — test-only, no buffer-lib dependency needed. */
    fun readText(path: String): String =
        memScoped {
            val fp = fopen(path, "r") ?: error("Cannot open $path")
            try {
                val sb = StringBuilder()
                val bufSize = 4096
                val buf = allocArray<ByteVar>(bufSize)
                while (true) {
                    val n = fread(buf, 1.convert(), (bufSize - 1).convert(), fp).toInt()
                    if (n <= 0) break
                    buf[n] = 0
                    sb.append(buf.toKString())
                }
                sb.toString()
            } finally {
                fclose(fp)
            }
        }

    // The committed quic-quiche/testcerts/cert.{crt,key} (public test fixtures), embedded so
    // the suite is self-contained on an iOS simulator whose cwd lacks the repo testcerts/ dir.
    private const val TEST_CERT_PEM =
        "-----BEGIN CERTIFICATE-----\n" +
            "MIIC7TCCAdUCFDuGBhl3l5Z++VCLkvaav4yteBonMA0GCSqGSIb3DQEBCwUAMEUx\n" +
            "CzAJBgNVBAYTAkFVMRMwEQYDVQQIDApTb21lLVN0YXRlMSEwHwYDVQQKDBhJbnRl\n" +
            "cm5ldCBXaWRnaXRzIFB0eSBMdGQwHhcNMjAwMzIzMTYwNzU0WhcNNDcwODA5MTYw\n" +
            "NzU0WjAhMQswCQYDVQQGEwJHQjESMBAGA1UEAwwJcXVpYy50ZWNoMIIBIjANBgkq\n" +
            "hkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAz5bOL7LD9kiIagcVrZqZ13ZcR0KhMuzs\n" +
            "brqULbZKyqC+uBRgINxYJ7LPnJ4LPYuCt/nAaQ7CLXfKgzAMFu8eIK6UEvZA6+7b\n" +
            "20E4rvOpPbTB/T4JbYZNQKyM9AEwr6j0P6vFgrWT7aBzhkmiqEe5vv/7ZOEGb+Ab\n" +
            "+cvMeszfBbk93nyzKdNaUuh95x7/p0Ow315np2PRuoT0QQnA9zE/9eZ3Jah3cNZn\n" +
            "NuQ6BDHlkegzTV5JhYYblRo/pmt2E9E0ha+NWsRLf3ZJUYhkYR3UqMltEKuLglCO\n" +
            "VWBbPmKd4IZUNIotpKMVQSVb9agNBF49hH9iBhN3fBm7Hp8KBpjJLwIDAQABMA0G\n" +
            "CSqGSIb3DQEBCwUAA4IBAQCo/Rn4spa5XFk0cCoKypP27DxePkGD9rQZk/CY4inV\n" +
            "JV16anZ1pr9yfO61+m3fRKTZq7yxtHRDWxDdROHx9LqV1dXLAmh1ecV9Kn6/796O\n" +
            "EHsOcVB0Lfi9Ili7//oUqlhGNploRuQbgWAXU+Eo1xJRWIXeedhzBSgEOMaQk3Zn\n" +
            "TdYFhP0/Ao/fEdI4VULv1A43ztnZIB2KXWgUQoFT32woL47eWge8LxxVmmH3STtz\n" +
            "nNcGnYxIorCQemDHDzMrvxRWgHxkpFGGqAhkFFyCmhKFPglKwt+yVTx26T8tShID\n" +
            "ISMj0rgVMptmtWKJfzNCvFG52gsuO4w3yGdjgjRRrBDm\n" +
            "-----END CERTIFICATE-----\n"

    private const val TEST_KEY_PEM =
        "-----BEGIN PRIVATE KEY-----\n" +
            "MIIEvgIBADANBgkqhkiG9w0BAQEFAASCBKgwggSkAgEAAoIBAQDPls4vssP2SIhq\n" +
            "BxWtmpnXdlxHQqEy7OxuupQttkrKoL64FGAg3Fgnss+cngs9i4K3+cBpDsItd8qD\n" +
            "MAwW7x4grpQS9kDr7tvbQTiu86k9tMH9Pglthk1ArIz0ATCvqPQ/q8WCtZPtoHOG\n" +
            "SaKoR7m+//tk4QZv4Bv5y8x6zN8FuT3efLMp01pS6H3nHv+nQ7DfXmenY9G6hPRB\n" +
            "CcD3MT/15nclqHdw1mc25DoEMeWR6DNNXkmFhhuVGj+ma3YT0TSFr41axEt/dklR\n" +
            "iGRhHdSoyW0Qq4uCUI5VYFs+Yp3ghlQ0ii2koxVBJVv1qA0EXj2Ef2IGE3d8Gbse\n" +
            "nwoGmMkvAgMBAAECggEBAMtFkpUmablKgTnBwjqCvs47OlUVK6AgW8x5qwuwC0Cr\n" +
            "ctXyLcc/vJry/1UPdVZIvDHGv+Cf8Qhw2r7nV49FiqzaBmki9aOR+3uRPB4kvr6L\n" +
            "t8Fw8+5pqlAAJu3wFGqN+M44N2mswDPaAAWpKTu7MGmVY+f+aT03qG1MYOiGoISK\n" +
            "gP6DHiinddD38spM2muyCUyFZk9a+aBEfaQzZoU3gc0yB6R/qBOWZ7NIoIUMicku\n" +
            "Zf3L6/06uunyZp+ueR83j1YWbg3JoYKlGAuQtDRF709+MQrim8lKTnfuHiBeZKYZ\n" +
            "GNLSo7lGjrp6ccSyfXmlA36hSfdlrWtZJ4+utZShftECgYEA+NNOFNa1BLfDw3ot\n" +
            "a6L4W6FE45B32bLbnBdg8foyEYrwzHLPFCbws1Z60pNr7NaCHDIMiKVOXvKQa78d\n" +
            "qdWuPUVJ83uVs9GI8tAo00RAvBn6ut9yaaLa8mIv6ZpfU20IgE5sDjB7IBY9tTVd\n" +
            "EDyJcDuKQXzQ48qmEw86wINQMd0CgYEA1ZMdt7yLnpDiYa6M/BuKjp7PWKcRlzVM\n" +
            "BcCEYHA4LJ6xEOH4y9DEx2y5ljwOcXgJhXAfAyGQr7s1xiP/nXurqfmdP8u7bawp\n" +
            "VwuWJ8Vv0ZXITaU0isezG2Dpnseuion3qSraWlmWUlWLVVgKETZmk7cF7VIXa0NT\n" +
            "LFREdObI5HsCgYBUbm8KRyi5Zxm4VNbgtTYM8ZYMmdLxPe2i85PjyAABT+IRncuC\n" +
            "jQwT7n5Swc9XWBpiMuFp5J3JPgmfZgRMwsMS61YClqbfk3Qi4FtaBMjqiu43Rubt\n" +
            "zWL56DNV0xoRlufRkcq8rdq5spJR0L+5aLFCMhHh0taW1QaxZPOMq4IkyQKBgQC3\n" +
            "GetubGzewqPyzuz77ri5URm+jW0dT4ofnE9hRpRCXMK9EJ52TkOGHYZ2cIKJcTno\n" +
            "dpl/27Tpk/ykJJSu9SnVDbVszkOf4OuIPty6uCAHdPxG5Q3ItTCulkVz5QmUqHf1\n" +
            "RlHxB8FCUSilQFdRLmx+03h3X9vID+4soQoXlwxAJQKBgE5SQpN+TG5V+E4zHgNd\n" +
            "6cy6gA5dGDJ0KbsgxJwlKTFA9nIcs2ssBxLY9U4x75EGuqpeVNmq6xwwmPtBs0rp\n" +
            "M3W4zdFrZQ3BneFRW7WbSBbsUSprkJW/p4GXa17GzGUq/MDXlGhNlApP1nknzFvE\n" +
            "xGaH0/H/TZxpLCogVP9npUkj\n" +
            "-----END PRIVATE KEY-----\n"
}
