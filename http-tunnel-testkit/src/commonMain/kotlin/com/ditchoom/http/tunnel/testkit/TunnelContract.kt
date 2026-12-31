@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.tunnel.testkit

import com.ditchoom.buffer.writeText
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.tunnel.TunnelOpen
import com.ditchoom.http.tunnel.TunnelRefusal
import com.ditchoom.http.tunnel.TunnelStream
import com.ditchoom.io.BidiStream
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.TestStartMarker
import com.ditchoom.io.testkit.awaitTeardown
import com.ditchoom.io.testkit.contract.BidiPair
import com.ditchoom.io.testkit.contract.BidiStreamContract
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.io.testkit.contract.PairClose
import com.ditchoom.io.testkit.contract.map
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What every byte tunnel HTTP opens does, whatever the version that carried it: io's [BidiStreamContract] on its two ends (the
 * opener's [TunnelStream] and the scripted server's), and what only a tunnel has:
 *
 * - an answer that does not switch is [TunnelRefusal.Declined] with the server's status;
 * - a connection lost before any answer is [TunnelRefusal.Unavailable], never a thrown exception;
 * - the server's reset ends the client's reads with `End.PeerReset` and fails its writes;
 * - [TunnelStream.abort] ends both directions: the server's reads end `End.PeerReset`.
 *
 * An opener subclasses it once, with a factory of [TunnelRig]s made by its own code.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public abstract class TunnelContract(
    private val rigs: ContractFactory<TunnelRig>,
) : BidiStreamContract(
        rigs.map {
            it.opened().let { open ->
                BidiPair(open.client, open.server, PairClose({ open.client.close() }, { open.client.abort() }))
            }
        },
    ) {
    @Test
    public fun aServerThatDoesNotSwitchIsADeclinedRefusalWithItsStatus() =
        runTunnelContract(rigs) {
            val rig = rigs.create()
            val opening = async { rig.opener.open(rig.request) }
            rig.peer.refuse(404)
            val refused = assertIs<TunnelOpen.Refused>(opening.await())
            val declined = assertIs<TunnelRefusal.Declined>(refused.why)
            assertEquals(404, declined.head.status.code)
        }

    @Test
    public fun aConnectionLostBeforeTheAnswerIsUnavailableNotAnException() =
        runTunnelContract(rigs) {
            val rig = rigs.create()
            val opening = async { rig.opener.open(rig.request) }
            rig.peer.lose()
            val refused = assertIs<TunnelOpen.Refused>(opening.await())
            assertIs<TunnelRefusal.Unavailable>(refused.why)
        }

    @Test
    public fun theServersResetEndsTheClientsReadsPeerResetAndFailsItsWrites() =
        runTunnelContract(rigs) {
            val open = rigs.create().opened()
            open.rig.peer.reset()
            assertIs<End.PeerReset>(open.client.readToEnd().end)
            val failure = open.client.write { writeText("late") }.failureOrFail()
            assertIs<End.PeerReset>(failure)
        }

    @Test
    public fun anAbortEndsBothDirectionsAndTheServersReadsEndPeerReset() =
        runTunnelContract(rigs) {
            val open = rigs.create().opened()
            open.client.abort()
            assertIs<End.PeerReset>(open.server.readToEnd().end)
        }

    @Test
    public fun theServerKeepsReadingWhatTheClientWrittenBeforeItsCloseWrite() =
        runTunnelContract(rigs) {
            val open = rigs.create().opened()
            open.client.write { writeText("request") }.mustSucceed()
            open.client.closeWrite().mustSucceed()
            val read = open.server.readToEnd()
            assertEquals("request", read.text)
            open.server.write { writeText("response") }.mustSucceed()
            open.server.closeWrite().mustSucceed()
            val answered = open.client.readToEnd()
            assertEquals("response", answered.text)
            assertTrue(answered.end === End.PeerFinished)
        }
}

/** An opened tunnel: [client] is what the opener answered, [server] the scripted server's end of it. */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class OpenedTunnel(
    val rig: TunnelRig,
    val client: TunnelStream,
    val server: BidiStream,
)

@ExperimentalHttpApi
@ExperimentalIoApi
internal suspend fun TunnelRig.opened(): OpenedTunnel =
    coroutineScope {
        val opening = async { opener.open(request) }
        val server = peer.accept()
        val open = assertIs<TunnelOpen.Opened>(opening.await())
        OpenedTunnel(this@opened, open.stream, server)
    }

/** Runs a tunnel contract body on real time, on one thread of [Dispatchers.Default], as the io stream contracts are run. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun runTunnelContract(
    factory: ContractFactory<*>,
    body: suspend CoroutineScope.() -> Unit,
): TestResult {
    TestStartMarker.record(Throwable())
    return runTest {
        withContext(Dispatchers.Default.limitedParallelism(1)) {
            try {
                body()
            } finally {
                awaitTeardown { factory.dispose() }
            }
        }
    }
}

private class ReadToEnd(
    val text: String,
    val end: End,
)

private suspend fun ReceiveStream.readToEnd(): ReadToEnd {
    val all = StringBuilder()
    val end = readEach { all.append(readString()) }
    return ReadToEnd(all.toString(), end)
}

private fun Outcome<*, *>.mustSucceed() {
    fold({ }, { throw AssertionError("expected the verb to succeed, it failed with $it") })
}

private fun Outcome<*, *>.failureOrFail(): Failure = fold({ throw AssertionError("expected a failure, the verb succeeded") }, { it })
