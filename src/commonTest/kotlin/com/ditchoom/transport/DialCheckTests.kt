@file:OptIn(InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpKind
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.outcome.FailureFacts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** [DialCheck] by itself: what its answers become, on a dispatcher and a clock the test drives. */
class DialCheckTests {
    private val target = Dial("example.test", 443)

    private fun at(text: String) = SocketAddress(IpAddress(text), Port(443))

    private fun TestScope.checking(check: DialCheck): TransportConfig =
        TransportConfig.Default.withEndWork(StandardTestDispatcher(testScheduler)).withDialCheck(check)

    private suspend fun TransportConfig.refusalOf(
        address: SocketAddress,
        translations: Translations = Translations.NotLookedFor,
    ): TransportFailure.Connect.NotAllowed = assertIs(assertFailsWith<TransportException> { asked(address, target, translations) }.failure)

    @Test
    fun aRefusalNamesTheAddressTheTargetAndTheReason() =
        runTest {
            val why = DialRefusal.Stated("not today")
            val failure = checking { DialAnswer.Refuse(why) }.refusalOf(at("192.0.2.1"))
            assertEquals(Dialed.Endpoint(at("192.0.2.1"), target), failure.dialed)
            assertEquals(why, failure.why)
            assertEquals(FailureFacts.State.NeverOpened, failure.state)
            assertEquals(FailureFacts.Cause.Local, failure.cause)
            assertEquals(FailureFacts.Retry.NotAsIs, failure.retry)
        }

    @Test
    fun anAllowedAddressIsAskedAboutOnce() =
        runTest {
            val asked = ArrayList<SocketAddress>()
            checking {
                asked += it
                DialAnswer.Allow
            }.asked(at("192.0.2.1"), target, Translations.NotLookedFor)
            assertEquals(listOf(at("192.0.2.1")), asked)
        }

    @Test
    fun whateverACheckThrowsIsARefusal() =
        runTest {
            for (thrown in listOf(IllegalStateException("x"), CancellationException("x"), AssertionError("x"))) {
                val why = checking { throw thrown }.refusalOf(at("192.0.2.1")).why
                assertSame(thrown, assertIs<DialRefusal.CheckThrew>(why).thrown)
            }
        }

    /** A worker that never gets to its work, as one whose check blocks. */
    private class StuckWorker : CoroutineDispatcher() {
        val queued = ArrayList<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            queued += block
        }
    }

    @Test
    fun aCheckThatOutlastsTheConnectTimeoutIsThatTimeoutAndItsLateAnswerIsDropped() =
        runTest {
            val worker = StuckWorker()
            var asked = 0
            val config =
                TransportConfig.Default.withConnectTimeout(5.seconds).withEndWork(worker).withDialCheck {
                    asked++
                    DialAnswer.Allow
                }
            val failure = assertFailsWith<TransportException> { config.admitWithin(at("192.0.2.1"), target) }.failure
            assertEquals(5.seconds, assertIs<TransportFailure.Timeout.Connect>(failure).deadline)
            assertEquals(5_000, testScheduler.currentTime)
            worker.queued.toList().forEach { it.run() }
            assertEquals(0, asked, "a check nobody waits for any more is not started")
        }

    @Test
    fun aCancelDoesNotWaitForASlowCheck() =
        runTest {
            val config = TransportConfig.Default.withEndWork(StuckWorker()).withDialCheck(DialCheck.PublicAddressesOnly)
            val dial = launch(start = CoroutineStart.UNDISPATCHED) { config.admitWithin(at("8.8.8.8"), target) }
            dial.cancel()
            dial.join()
            assertEquals(0, testScheduler.currentTime)
        }

    @Test
    fun noCheckAsksNothingAndNeedsNoWorker() =
        runTest {
            val worker = StuckWorker()
            TransportConfig.Default.withEndWork(worker).admitWithin(at("127.0.0.1"), target)
            TransportConfig.Default.withEndWork(worker).admit(at("127.0.0.1"), target)
            assertTrue(worker.queued.isEmpty())
        }

    @Test
    fun publicAddressesOnly() {
        fun answer(text: String) = DialCheck.PublicAddressesOnly.check(at(text))
        for (text in listOf("8.8.8.8", "2606:4700:4700::1111", "::ffff:8.8.8.8", "168.63.129.15")) {
            assertEquals(DialAnswer.Allow, answer(text), text)
        }
        for ((text, kind) in listOf(
            "127.0.0.1" to IpKind.Loopback,
            "0.0.0.0" to IpKind.Unspecified,
            "0.1.2.3" to IpKind.Unspecified,
            "10.0.0.1" to IpKind.Private,
            "169.254.169.254" to IpKind.LinkLocal,
            "::ffff:169.254.169.254" to IpKind.LinkLocal,
            "100.100.100.200" to IpKind.CarrierNat,
            "192.0.0.192" to IpKind.Reserved,
            "fd00:ec2::254" to IpKind.Private,
            "fd20:ce::254" to IpKind.Private,
            "2001:0:808:808::f7f7:f7f7" to IpKind.Reserved,
        )) {
            assertEquals(DialAnswer.Refuse(DialRefusal.NotPublic(kind)), answer(text), text)
        }
        // 168.63.129.16 is a83f:8110.
        for (text in listOf("168.63.129.16", "::ffff:168.63.129.16", "64:ff9b::a83f:8110", "2002:a83f:8110::1")) {
            assertEquals(DialAnswer.Refuse(DialRefusal.CloudInternal), answer(text), text)
        }
    }

    private fun translating(vararg made: String) =
        Translations.ByDns {
            assertEquals(Host("ipv4only.arpa"), it)
            Resolution.Resolved(made.map { text -> IpAddress(text) })
        }

    /** Each prefix length of RFC 6052 section 2.2: `ipv4only.arpa` and 10.0.0.1 as the network's NAT64 writes them. */
    @Test
    fun anAddressTheNetworkTranslatesIsAlsoAskedAboutAsTheIpv4AddressItReaches() =
        runTest {
            for ((discovery, inner) in listOf(
                "2a00:db8:c000:aa::" to "2a00:db8:a00:1::",
                "2a00:db8:1c0:0:aa::" to "2a00:db8:10a:0:1::",
                "2a00:db8:122:c000:0:aa00::" to "2a00:db8:122:a00:0:100::",
                "2a00:db8:122:3c0:0:ab::" to "2a00:db8:122:30a:0:1::",
                "2a00:db8:122:344:c0:0:aa00::" to "2a00:db8:122:344:a:0:100::",
                "2a00:db8:122:344::c000:aa" to "2a00:db8:122:344::a00:1",
            )) {
                val network = translating("192.0.0.170", discovery, "192.0.0.171")
                val config = checking(DialCheck.PublicAddressesOnly)
                val failure = config.refusalOf(at(inner), network)
                assertEquals(DialRefusal.NotPublic(IpKind.Private), failure.why, inner)
                assertEquals(at(inner), failure.dialed.address, "the address that was to be dialled")
                config.asked(at("2606:4700:4700::1111"), target, network)
            }
        }

    @Test
    fun aNetworkThatTranslatesNothingChangesNothing() =
        runTest {
            val config = checking(DialCheck.PublicAddressesOnly)
            for (network in listOf(
                translating("192.0.0.170", "192.0.0.171"),
                Translations.ByDns { Resolution.NoAddress(it) },
                Translations.ByDns { Resolution.Failed(it, ResolveFailure.NotFound) },
            )) {
                config.asked(at("2a00:db8:122:344::a00:1"), target, network)
            }
        }

    @Test
    fun aNetworkThatCannotBeAskedIsARefusalAndOnlyIpv6IsAskedAbout() =
        runTest {
            val config = checking(DialCheck.PublicAddressesOnly)
            val failing = Translations.ByDns { Resolution.Failed(it, ResolveFailure.TimedOut) }
            assertEquals(DialRefusal.TranslationUnknown(ResolveFailure.TimedOut), config.refusalOf(at("2a00::1"), failing).why)
            config.asked(at("8.8.8.8"), target, failing)
        }

    private suspend fun raceOf(
        pacing: ConnectPacing,
        outcomes: List<TransportFailure>,
    ): TransportFailure =
        assertFailsWith<TransportException> {
            connectRace(
                candidates = outcomes,
                dialedOf = { Dialed.Target(target) },
                pacing = pacing,
                verdict = AttemptVerdict::of,
                close = { },
            ) { throw TransportException(it) }
        }.failure

    @Test
    fun aRefusedAddressIsTheErrorOnlyWhenEveryOneWas() =
        runTest {
            fun refused(last: String) = TransportFailure.Connect.NotAllowed(Dialed.Endpoint(at(last), target), DialRefusal.CloudInternal)
            val dialled = TransportFailure.Connect.Refused(Dialed.Endpoint(at("192.0.2.9"), target))
            for (pacing in listOf(ConnectPacing.Sequential, ConnectPacing.Simultaneous, ConnectPacing.Staggered.RECOMMENDED)) {
                assertEquals(dialled, raceOf(pacing, listOf(dialled, refused("192.0.2.1"))), "$pacing")
                assertEquals(dialled, raceOf(pacing, listOf(refused("192.0.2.1"), dialled)), "$pacing")
                assertEquals(refused("192.0.2.2"), raceOf(pacing, listOf(refused("192.0.2.1"), refused("192.0.2.2"))), "$pacing")
            }
            assertEquals(0, testScheduler.currentTime, "a refusal starts the next address at once")
        }
}
