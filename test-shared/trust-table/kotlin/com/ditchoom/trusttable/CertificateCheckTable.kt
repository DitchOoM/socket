@file:OptIn(com.ditchoom.transport.InsecureTlsApi::class) // a verifier alone decides

package com.ditchoom.trusttable

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.KeyPin
import com.ditchoom.transport.tls.KeyPins
import com.ditchoom.transport.tls.ServerCertVerdict
import com.ditchoom.transport.tls.ServerCertVerifier
import com.ditchoom.transport.tls.TrustedRoots
import kotlin.test.assertEquals
import kotlin.test.fail

// What every engine answers for each check against each server: one table for TLS over TCP, QUIC and HTTP on every platform. An engine plugs in
// as a TrustTableEngine; a cell in which two engines differ is a red test.

/** The name every server of the table is dialled by. */
const val TABLE_HOST = "table.test"

/** The servers of the table; the build makes their certificates ([TableCertificates]). */
enum class TableServer(
    val identity: TableIdentity,
) {
    /** Signed by the table's authority for [TABLE_HOST], for 14 days, with a P-256 key: nothing is wrong with it. */
    Good(TableCertificates.GOOD),
    WrongName(TableCertificates.WRONG_NAME),
    Expired(TableCertificates.EXPIRED),
    UnknownAuthority(TableCertificates.UNKNOWN_AUTHORITY),

    /** As [Good], with a key of its own. */
    AnotherKey(TableCertificates.ANOTHER_KEY),

    /** [AnotherKey], which sends the certificate of [Good] after its own: it is in the list, and not on the path. */
    PinnedAddedToTheList(TableCertificates.ANOTHER_KEY.sendingToo(TableCertificates.GOOD)),
    SelfSigned(TableCertificates.SELF_SIGNED),

    /** As [Good], for 90 days, with a key of its own. */
    NinetyDays(TableCertificates.NINETY_DAYS),
}

/** What a server presents: PEM, its own certificate first; [pin] and [hash] are those of its own certificate, worked out by the build. */
class TableIdentity(
    val chainPem: String,
    val keyPem: String,
    private val pin: String,
    private val hashHex: String,
) {
    fun keyPin(): KeyPin = KeyPin.parse(pin).fold({ it }, { fail("$it") })

    fun certificateHash(): CertificateHash {
        val digest = BufferFactory.managed().allocate((hashHex.length / 2).bytes)
        hashHex.chunked(2).forEach { digest.writeByte(it.toInt(16).toByte()).let { } }
        digest.resetForRead()
        return CertificateHash.sha256(digest).fold({ it }, { fail("$it") })
    }

    fun sendingToo(other: TableIdentity) = TableIdentity(chainPem + other.chainPem, keyPem, pin, hashHex)
}

/** The answer to one connect. */
enum class TableAnswer {
    /** The connection was handed over. */
    Opens,

    /** [TrustFailure.Chain]. */
    Chain,

    /** [TrustFailure.Key]. */
    Key,

    /** [TrustFailure.Pin]. */
    Hash,

    /** The engine cannot make this check yet; no release has such an engine. */
    NotBuiltYet,
    ;

    companion object {
        fun of(why: TrustFailure): TableAnswer =
            when (why) {
                is TrustFailure.Chain -> Chain
                is TrustFailure.Key -> Key
                is TrustFailure.Hash -> Hash
                is TrustFailure.Alerted -> fail("the table asks for the reason, and the engine knows only $why")
            }
    }
}

/** An engine under test. */
interface TrustTableEngine {
    /** Starts a server that presents [identity], all its certificates in their order, and runs [block] with what [dial] needs to reach it. */
    suspend fun serving(
        identity: TableIdentity,
        block: suspend (port: Int) -> Unit,
    )

    /** Connects to [TABLE_HOST], which is this host, on [port]. */
    suspend fun dial(
        port: Int,
        check: CertificateCheck,
    ): TableAnswer
}

/** One row: a check, and its answer for each of [TableServer]. */
class TableRow(
    val name: String,
    val check: CertificateCheck,
    val answers: List<TableAnswer>,
)

object CertificateCheckTable {
    private const val COLUMNS = 8

    private fun pem(text: String): ReadBuffer = text.toReadBuffer()

    private val table = TableCertificates.AUTHORITY_PEM

    private fun only(): TrustedRoots = TrustedRoots.only(pem(table)).fold({ it }, { fail("$it") })

    private fun beside(): TrustedRoots = TrustedRoots.systemAnd(pem(table)).fold({ it }, { fail("$it") })

    private val agrees = ServerCertVerifier { ServerCertVerdict.Trusted }
    private val refuses = ServerCertVerifier { ServerCertVerdict.Rejected("the table's verifier says no") }
    private val throws = ServerCertVerifier { throw IllegalStateException("the table's verifier is broken") }

    private fun row(
        name: String,
        check: CertificateCheck,
        answers: String,
    ) = TableRow(
        name,
        check,
        answers.split(' ').filter { it.isNotEmpty() }.map { cell ->
            TableAnswer.entries.single { it.name.equals(cell, ignoreCase = true) }
        },
    ).also { check(it.answers.size == COLUMNS) { "$name has ${it.answers.size} answers" } }

    fun rows(): List<TableRow> {
        val required = CertificateCheck.Required.Default
        val own = required.withRoots(only())
        val good = TableServer.Good.identity
        val named =
            CertificateCheck.ShortLivedCertificate.of(
                good.certificateHash(),
                TableServer.Expired.identity.certificateHash(),
                TableServer.SelfSigned.identity.certificateHash(),
                TableServer.NinetyDays.identity.certificateHash(),
            )
        val key = CertificateCheck.PinnedKey.of(KeyPins.of(good.keyPin()))
        return listOf(
            //                                                       good  name  expired unknown another added self  ninety
            row("the system's roots", required, "                     chain chain chain  chain   chain   chain chain chain"),
            row("own roots only", own, "                              opens chain chain  chain   opens   opens chain opens"),
            row("own beside the system", required.withRoots(beside()), "opens chain chain chain  opens   opens chain opens"),
            row(
                "no name check",
                own.withHostnameCheck(HostnameCheck.Skipped),
                "                                                     opens opens chain  chain   opens   opens chain opens",
            ),
            row(
                "a pin beside a chain",
                own.withPins(KeyPins.of(good.keyPin())),
                "                                                     opens chain chain  chain   key     key   chain key",
            ),
            row(
                "a pin beside own roots and the system's",
                required.withRoots(beside()).withPins(KeyPins.of(good.keyPin())),
                "                                                     opens chain chain  chain   key     key   chain key",
            ),
            row(
                "the authority's key as a pin",
                own.withPins(KeyPins.of(TableCertificates.authorityPin())),
                "                                                     opens chain chain  chain   opens   opens chain opens",
            ),
            row("a pinned key", key, "                                opens key   key    key     key     key   key   key"),
            row(
                "the pinned keys of an expired and a self-signed one",
                CertificateCheck.PinnedKey.of(
                    KeyPins.of(TableServer.Expired.identity.keyPin(), TableServer.SelfSigned.identity.keyPin()),
                ),
                "                                                     key   key   opens  key     key     key   opens key",
            ),
            row("a short-lived certificate", named, "                 opens hash  hash   hash    hash    hash  opens hash"),
            row("a verifier that agrees", own.withVerifiers(listOf(agrees)), "opens chain chain chain opens opens chain opens"),
            row(
                "one of two verifiers refuses",
                own.withVerifiers(listOf(agrees, refuses)),
                "chain chain chain chain chain chain chain chain",
            ),
            row("a verifier that throws", own.withVerifiers(listOf(throws)), "chain chain chain chain chain chain chain chain"),
            row("a pinned key and a verifier", key.withVerifiers(listOf(refuses)), "chain key key key key key key key"),
            row("a hash and a verifier", named.withVerifiers(listOf(refuses)), "chain hash hash hash hash hash chain hash"),
            row(
                "only a verifier, which agrees",
                CertificateCheck.VerifiersOnly.of(agrees),
                "opens opens opens opens opens opens opens opens",
            ),
            row(
                "only verifiers, one refuses",
                CertificateCheck.VerifiersOnly.of(agrees, refuses),
                "chain chain chain chain chain chain chain chain",
            ),
            row("nothing", CertificateCheck.Skipped, "                opens opens opens  opens   opens   opens opens opens"),
        )
    }

    /** Runs every row against every server on [engine]; a row that [notBuiltYet] names answers that for all of them. */
    suspend fun run(
        engine: TrustTableEngine,
        notBuiltYet: Set<String> = emptySet(),
    ) {
        val rows = rows()
        check(rows.map { it.name }.containsAll(notBuiltYet)) { "not in the table: ${notBuiltYet - rows.map { it.name }.toSet()}" }
        val wrong = mutableListOf<String>()
        for (server in TableServer.entries) {
            engine.serving(server.identity) { port ->
                for (row in rows) {
                    val expected = if (row.name in notBuiltYet) TableAnswer.NotBuiltYet else row.answers[server.ordinal]
                    // Twice: a session that the first connection won must not answer for the check.
                    repeat(2) { turn ->
                        val answer = engine.dial(port, row.check)
                        if (answer != expected) wrong += "'${row.name}' against $server, connect ${turn + 1}: $answer, not $expected"
                    }
                }
            }
        }
        assertEquals(emptyList(), wrong, wrong.joinToString("\n"))
    }

    /**
     * No session crosses two checks: against each server, each check is asked right after each other one, so a session that either won is there to
     * be offered. An engine that offers it opens a connection that the check refuses.
     */
    suspend fun runEveryPair(
        engine: TrustTableEngine,
        notBuiltYet: Set<String> = emptySet(),
    ) {
        val rows = rows().filterNot { it.name in notBuiltYet }
        val wrong = mutableListOf<String>()
        for (server in TableServer.entries) {
            val open = rows.filter { it.answers[server.ordinal] == TableAnswer.Opens }
            val refused = rows.filter { it.answers[server.ordinal] != TableAnswer.Opens }
            engine.serving(server.identity) { port ->
                for (first in open) {
                    for (second in refused) {
                        engine.dial(port, first.check).let { }
                        val answer = engine.dial(port, second.check)
                        val expected = second.answers[server.ordinal]
                        if (answer != expected) wrong += "'${second.name}' after '${first.name}' against $server: $answer, not $expected"
                    }
                }
            }
        }
        assertEquals(emptyList(), wrong, wrong.joinToString("\n"))
    }
}
