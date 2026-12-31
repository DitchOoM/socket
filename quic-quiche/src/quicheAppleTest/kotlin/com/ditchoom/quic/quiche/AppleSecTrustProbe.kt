@file:OptIn(ExperimentalEncodingApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.tls.SystemTrustVerdict
import com.ditchoom.transport.tls.evaluateWithSecTrust
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.reflect.KClass
import kotlin.time.Duration.Companion.seconds

/** The DER certificates of the PEM fixture [file] (a build-generated or committed `testcerts/` name). */
internal fun pemChainOf(file: String): List<ReadBuffer> =
    AppleTestCerts
        .readText(AppleTestCerts.requireGenerated(file))
        .split("-----BEGIN CERTIFICATE-----")
        .drop(1)
        .map { block ->
            val der = Base64.Mime.decode(block.substringBefore("-----END CERTIFICATE-----").filterNot { it.isWhitespace() })
            BufferFactory.deterministic().allocate(der.size.bytes).apply {
                der.forEach { writeByte(it) }
                resetForRead()
            }
        }

/**
 * Whether Security.framework can evaluate a certificate chain at all in this process.
 *
 * A test binary run by `simctl spawn --standalone` has no trust daemon (`trustd`) to ask, so every evaluation
 * answers errSecInternal (-26276), the valid cases included. A test that expects a refusal then passes for the
 * wrong reason and one that expects an acceptance fails, so neither says anything about the code under test.
 * This evaluates one case that must be accepted (the localhost certificate as its own only anchor, for the name
 * `localhost`) once per process; every SecTrust test runs through [runningOnlyWhenSecTrustWorks], which records a
 * loud skip when that case is not accepted and never runs the body, so a refusal assertion is reached only after
 * the probe has shown the system can accept.
 */
internal object AppleSecTrustProbe {
    sealed interface Outcome {
        data object Works : Outcome

        /** [why] is the verdict the known-good case came to, or that it came to none. */
        data class CannotEvaluate(
            val why: String,
        ) : Outcome
    }

    private val lock = Mutex()
    private var known: Outcome? = null

    private const val ANSWER_WITHIN_SECONDS = 45

    suspend fun outcome(): Outcome =
        lock.withLock {
            known ?: probe().also { known = it }
        }

    private suspend fun probe(): Outcome {
        val chain = pemChainOf("localhost.crt")
        // On Dispatchers.Default so the time limit is real time: the tests call this from a test scope that skips delays.
        val verdict =
            withContext(Dispatchers.Default) {
                withTimeoutOrNull(ANSWER_WITHIN_SECONDS.seconds) { evaluateWithSecTrust("localhost", chain, anchors = chain) }
            }
        return when (verdict) {
            is SystemTrustVerdict.Trusted -> Outcome.Works
            null -> Outcome.CannotEvaluate("no answer within ${ANSWER_WITHIN_SECONDS}s")
            else -> Outcome.CannotEvaluate("a known-good self-anchored certificate was answered $verdict")
        }
    }

    /**
     * Runs [block] only when [outcome] is [Outcome.Works]; otherwise records a loud skip for [site] and returns
     * without running it.
     */
    suspend fun runningOnlyWhenSecTrustWorks(
        site: KClass<*>,
        block: suspend () -> Unit,
    ) {
        when (val outcome = outcome()) {
            Outcome.Works -> block()
            is Outcome.CannotEvaluate ->
                recordSkip(
                    site,
                    SkipReason.SimulatorLacksNetworkServices(
                        "SecTrust cannot evaluate here (${outcome.why}): no trust daemon, as in a simulator launched by " +
                            "`simctl spawn --standalone`; set IOS_SIMULATOR_BOOTED_UDID to a booted simulator to run these. " +
                            "A refusal asserted here would pass for the wrong reason, so the test did not run",
                    ),
                )
        }
    }
}
