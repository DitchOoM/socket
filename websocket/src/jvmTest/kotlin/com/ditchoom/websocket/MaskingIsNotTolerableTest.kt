package com.ditchoom.websocket

import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A security rule cannot be tolerated: the line that would is handed to the compiler, which refuses it. The control (the
 * same line with the one relaxable rule) compiles, so a refusal is the type's and not a typo's. Client masking exists
 * so a proxy cannot be made to cache attacker-chosen bytes as a response (RFC 6455 section 10.3).
 */
class MaskingIsNotTolerableTest {
    private val prelude = "package probe\nimport com.ditchoom.websocket.*\n"

    @Test
    fun theControlCompiles() {
        val r = CompileProbe.compile(prelude + "fun f() = WsRequest(\"h\", \"/\").tolerate(WsViolation.InvalidUtf8)\n")
        assertIs<CompileProbe.Result.Compiled>(r, (r as? CompileProbe.Result.Refused)?.messages)
    }

    @Test
    fun maskingCannotBeTolerated() {
        val r = CompileProbe.compile(prelude + "fun f() = WsRequest(\"h\", \"/\").tolerate(WsViolation.MaskedFrame)\n")
        assertIs<CompileProbe.Result.Refused>(r)
        assertTrue(r.messages.isNotEmpty())
    }

    @Test
    fun noOtherFixedRuleCanBeToleratedEither() {
        for (name in listOf(
            "ReservedBits",
            "ReservedOpcode",
            "BadControlFrame",
            "UnexpectedContinuation",
            "ExpectedContinuation",
            "BadClose",
            "InflateFailed",
            "BadLength",
            "DataAfterClose",
        )) {
            val r = CompileProbe.compile(prelude + "fun f() = WsRequest(\"h\", \"/\").tolerate(WsViolation.$name)\n")
            assertIs<CompileProbe.Result.Refused>(r, name)
        }
    }

    @Test
    fun aPolicyRefusesItToo() {
        val r =
            CompileProbe.compile(
                prelude + "fun f() = com.ditchoom.sansio.PeerPolicy.strict<WsViolation>().tolerate(WsViolation.MaskedFrame)\n",
            )
        assertIs<CompileProbe.Result.Refused>(r)
    }
}
