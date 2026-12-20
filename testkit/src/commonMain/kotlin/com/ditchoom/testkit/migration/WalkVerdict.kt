package com.ditchoom.testkit.migration

import com.ditchoom.io.testkit.echo.EchoLivenessVerdict
import com.ditchoom.io.testkit.echo.RunLiveness
import com.ditchoom.outcome.Value

/**
 * The `447-VERDICT` for one connection, with echo liveness in front of the pool verdict: a path
 * that migrated and then answered no echo has not been validated, whatever its probes said.
 */
public sealed interface ConnectionVerdict {
    public val pool: PoolRecoveryVerdict
    public val line: String

    @Value
    public class Standing(
        override val pool: PoolRecoveryVerdict,
    ) : ConnectionVerdict {
        override val line: String get() = pool.line
    }

    @Value
    public class Silenced(
        override val pool: PoolRecoveryVerdict,
        val silent: EchoLivenessVerdict.Silent,
    ) : ConnectionVerdict {
        override val line: String
            get() =
                "FAIL — no answered echo for ${silent.longestQuiet.length} (limit ${silent.limit}), so the path layer's " +
                    "verdict is void; on its own it read: ${pool.line}"
    }
}

/** The `447-VERDICT run` line, gated the same way by the run's worst connection. */
public sealed interface RunVerdict {
    public val pool: PoolRecoveryVerdict
    public val line: String

    @Value
    public class Standing(
        override val pool: PoolRecoveryVerdict,
        val connections: Int,
    ) : RunVerdict {
        override val line: String get() = pool.runLine(connections)
    }

    /** No attempt established a connection, so there is no path and no stream to judge. */
    @Value
    public class NoConnection(
        override val pool: PoolRecoveryVerdict,
    ) : RunVerdict {
        override val line: String get() = "INCONCLUSIVE — no connection was established, so there is nothing to judge"
    }

    @Value
    public class Silenced(
        override val pool: PoolRecoveryVerdict,
        val silent: RunLiveness.Silent,
    ) : RunVerdict {
        override val line: String
            get() =
                "FAIL — connection ${silent.worstConnection} went ${silent.longestQuiet.length} without an answered echo " +
                    "(limit ${silent.limit}); a path that answers no echo has not been validated, so the path layer's " +
                    "verdict is void; on its own it read: ${pool.runLine(silent.connections)}"
    }
}

public fun PoolRecoveryVerdict.forConnection(liveness: EchoLivenessVerdict): ConnectionVerdict =
    when (liveness) {
        is EchoLivenessVerdict.Live -> ConnectionVerdict.Standing(this)
        is EchoLivenessVerdict.Silent -> ConnectionVerdict.Silenced(this, liveness)
    }

public fun PoolRecoveryVerdict.forRun(
    connections: Int,
    liveness: RunLiveness,
): RunVerdict =
    when (liveness) {
        RunLiveness.NeverConnected -> RunVerdict.NoConnection(this)
        is RunLiveness.Live -> RunVerdict.Standing(this, connections)
        is RunLiveness.Silent -> RunVerdict.Silenced(this, liveness)
    }
