package com.ditchoom.sansio

import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The proof that a rule with no [Tolerable] cannot be tolerated: the line is handed to the compiler, which refuses it,
 * while the same line with a relaxable leaf (the control) compiles, so a refusal is the type's and not a typo's.
 */
class NotTolerableDoesNotCompileTest {
    private val prelude = "package probe\nimport com.ditchoom.sansio.*\n"

    @Test
    fun theControlCompiles() {
        val r = CompileProbe.compile(prelude + "fun f() = Tolerance.none<ToyViolation>().tolerate(ToyViolation.Soft)\n")
        assertIs<CompileProbe.Result.Compiled>(r, (r as? CompileProbe.Result.Refused)?.messages)
    }

    @Test
    fun aHardRuleCannotBeToleratedInASet() {
        val r = CompileProbe.compile(prelude + "fun f() = Tolerance.none<ToyViolation>().tolerate(ToyViolation.Hard)\n")
        assertIs<CompileProbe.Result.Refused>(r)
    }

    @Test
    fun aHardRuleCannotBeToleratedInAPolicy() {
        val r = CompileProbe.compile(prelude + "fun f() = PeerPolicy.strict<ToyViolation>().tolerate(ToyViolation.Hard)\n")
        assertIs<CompileProbe.Result.Refused>(r)
    }

    @Test
    fun aHardRuleCannotBeAskedAsTolerated() {
        val r = CompileProbe.compile(prelude + "fun f(rules: PeerRules<ToyViolation>) = rules.tolerated(ToyViolation.Hard)\n")
        assertIs<CompileProbe.Result.Refused>(r)
        assertTrue(r.messages.isNotEmpty())
    }
}
