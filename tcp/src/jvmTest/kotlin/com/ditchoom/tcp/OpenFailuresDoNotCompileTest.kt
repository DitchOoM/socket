package com.ditchoom.tcp

import kotlin.test.Test
import kotlin.test.assertIs

/**
 * The proofs that what an open and a bind fail with is a type: a case a call cannot have is not in its type, a `when` over the groups needs
 * every group and no `else`, and a `when` that names the cases of a group must also name the group, so that a case can be added later.
 * Each refusal has a control that compiles, so a refusal is the type's and not a typo's.
 */
class OpenFailuresDoNotCompileTest {
    private val prelude =
        "package probe\nimport com.ditchoom.address.*\nimport com.ditchoom.tcp.*\nimport com.ditchoom.transport.*\n" +
            "import com.ditchoom.outcome.*\n"

    private fun compiles(body: String) {
        val r = CompileProbe.compile(prelude + body)
        assertIs<CompileProbe.Result.Compiled>(r, (r as? CompileProbe.Result.Refused)?.messages)
    }

    private fun refused(body: String) {
        assertIs<CompileProbe.Result.Refused>(CompileProbe.compile(prelude + body))
    }

    @Test
    fun theControlsCompile() {
        compiles("suspend fun f(): Outcome<Unit, NotOpened> = connectTcp(Dial(\"h\", 1), ClientTls.Plaintext) { }\n")
        compiles("suspend fun f(): Outcome<Unit, NotBound> = bindTcp(BindTo.loopback(LocalPort.Ephemeral), ServerTls.Plaintext) { }\n")
        compiles("fun f(x: NotOpened.TurnedAway.PortClosed): NotOpened = x\n")
        compiles("fun f(x: NotOpened.NoNetwork): UdpNotOpened = x\n")
        compiles("fun f(x: NotBound.PortTaken.AddressInUse): NotBound = x\n")
        compiles("fun f(x: ScopeEnded): NotBound = x\n")
        compiles("fun f(x: ScopeEnded): NotOpened = x\n")
        compiles(
            "fun f(x: NotOpened): Int = when (x) { is NotOpened.NameNotFound -> 1; is NotOpened.NoNetwork -> 2; " +
                "is NotOpened.NoAnswer -> 3; " +
                "is NotOpened.TurnedAway -> 4; is NotOpened.NotSecure -> 5; is NotOpened.NotAllowed -> 6; is NotOpened.NothingLeft -> 7; " +
                "is NotOpened.BadSetup -> 8; is NotOpened.OwnerEnded -> 9; is NotOpened.NotKnown -> 10 }\n",
        )
        compiles("fun f(x: NotOpened.TurnedAway): Int = when (x) { is NotOpened.TurnedAway.PortClosed -> 1; else -> 2 }\n")
    }

    @Test
    fun aWhenOverTheGroupsNeedsEveryGroup() {
        refused("fun f(x: NotOpened): Int = when (x) { is NotOpened.NameNotFound -> 1 }\n")
        refused("fun f(x: NotBound): Int = when (x) { is NotBound.PortTaken -> 1; is NotBound.NoSuchAddress -> 2 }\n")
    }

    /** A group's cases may grow: a `when` that lists them and names no group and no `else` is refused, so adding one is no break. */
    @Test
    fun aWhenOverTheCasesOfAGroupNeedsTheGroupOrAnElse() {
        refused(
            "fun f(x: NotOpened.TurnedAway): Int = when (x) { is NotOpened.TurnedAway.PortClosed -> 1; is NotOpened.TurnedAway.Reset -> 2 }\n",
        )
        refused("fun f(x: NotBound.PortTaken): Int = when (x) { is NotBound.PortTaken.AddressInUse -> 1 }\n")
    }

    @Test
    fun aCaseACallCannotHaveIsNotOfItsType() {
        refused("fun f(x: NotBound.PortTaken.AddressInUse): NotOpened = x\n")
        refused("fun f(x: NotOpened.TurnedAway.PortClosed): NotBound = x\n")
        refused("fun f(x: NotOpened.TurnedAway.PortClosed): UdpNotOpened = x\n")
        refused("fun f(x: NotOpened.NoAnswer.Silent): UdpNotOpened = x\n")
        refused("fun f(x: End.Lost): NotOpened = x\n")
        refused("fun f(x: TransportFailure.Connect.Refused): NotOpened = x\n")
    }

    @Test
    fun theOldWhyIsGone() {
        refused("fun f(x: NotOpened) = x.why\n")
        refused("fun f(x: NotBound) = x.why\n")
    }
}
