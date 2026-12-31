package com.ditchoom.tcp

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.Clocks
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.KeyPins
import com.ditchoom.transport.tls.ServerCertVerdict
import com.ditchoom.transport.tls.ServerCertVerifier
import com.ditchoom.transport.tls.TrustedRoots
import com.ditchoom.trusttable.CertificateCheckTable
import com.ditchoom.trusttable.TableCertificates
import com.ditchoom.trusttable.TableServer
import kotlin.test.Test
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.fail

/** Sessions live in a context, so whoever gets the same context may resume: only an equal check does, and the store of contexts has a bound. */
class TlsClientContextsKeptTests {
    private val contexts = TlsClientContexts(Clocks.System.wall)

    private fun contextOf(check: CertificateCheck) = contexts.of(TlsConfig.Default.withCertificateCheck(check))

    private fun own() = TrustedRoots.only(TableCertificates.AUTHORITY_PEM.toReadBuffer()).fold({ it }, { fail("$it") })

    @Test
    fun onlyAnEqualCheckGetsTheSameContext() {
        val made = CertificateCheckTable.rows().map { it to contextOf(it.check) }
        for ((i, one) in made.withIndex()) {
            for (other in made.drop(i + 1)) assertNotSame(one.second, other.second, "${one.first.name} / ${other.first.name}")
        }
        assertSame(
            contextOf(CertificateCheck.Required.Default.withRoots(own())),
            contextOf(CertificateCheck.Required.Default.withRoots(own())),
        )
    }

    @Test
    fun aCheckWithAVerifierHasAContextOfItsOwnEachTime() {
        val asked = CertificateCheck.Required.Default.withVerifiers(listOf(ServerCertVerifier { ServerCertVerdict.Trusted }))
        assertNotSame(contextOf(asked), contextOf(asked))
    }

    @Test
    fun theContextsUsedLastAreKeptAndNoMore() {
        val pins = TableServer.entries.map { it.identity.keyPin() }.distinct()
        val checks = pins.flatMap { a -> pins.map { b -> CertificateCheck.PinnedKey.of(KeyPins.of(a, b)) } }.distinct()
        check(checks.size > TlsClientContexts.MOST)
        val usual = contextOf(CertificateCheck.Required.Default)
        val first = contextOf(checks.first())
        for (one in checks.drop(1)) {
            contextOf(one).let { }
            assertSame(usual, contextOf(CertificateCheck.Required.Default), "one in use stays")
        }
        assertNotSame(first, contextOf(checks.first()), "one not used for ${TlsClientContexts.MOST} others is gone")
    }
}
