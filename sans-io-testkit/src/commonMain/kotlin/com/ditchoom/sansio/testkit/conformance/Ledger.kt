package com.ditchoom.sansio.testkit.conformance

/** Where one external case is accounted for. Exactly one per pinned id. */
public sealed interface Disposition {
    /** A row of the table named [table] stands for it: the row with id [row] (usually the same id). */
    public class InProcess(
        public val table: String,
        public val row: CaseId,
    ) : Disposition {
        override fun equals(other: Any?): Boolean = other is InProcess && other.table == table && other.row == row

        override fun hashCode(): Int = 31 * table.hashCode() + row.hashCode()

        override fun toString(): String = "InProcess($table, ${row.source})"
    }

    /** Several rows of the table named [table] stand for it together (one per packet type, per version, per cut of a rule). */
    public class InRows(
        public val table: String,
        public val rows: List<CaseId>,
    ) : Disposition {
        init {
            require(rows.size > 1) { "InRows names several rows; one row is InProcess" }
        }

        override fun equals(other: Any?): Boolean = other is InRows && other.table == table && other.rows == rows

        override fun hashCode(): Int = 31 * table.hashCode() + rows.hashCode()

        override fun toString(): String = "InRows($table, ${rows.joinToString { it.source }})"
    }

    /**
     * A row of [table] runs the case and pins what our stack does today, which is not what the RFC requires: [deviation]
     * says both. The row holds the stack to today's behaviour, so a fix (ours, or a patched dependency) flips it
     * deliberately, and a row whose behaviour starts to match the RFC fails as stale.
     */
    public class Deviates(
        public val table: String,
        public val row: CaseId,
        public val deviation: Deviation,
    ) : Disposition {
        override fun equals(other: Any?): Boolean =
            other is Deviates && other.table == table && other.row == row && other.deviation == deviation

        override fun hashCode(): Int = (31 * table.hashCode() + row.hashCode()) * 31 + deviation.hashCode()

        override fun toString(): String = "Deviates($table, ${row.source}, $deviation)"
    }

    /**
     * Existing tests that are not rows of a table stand for it, each as `Class#method` (several when one case needs
     * more than one). A name is evidence a reader follows; a build that can read sources checks it exists.
     */
    public class InTests(
        public val tests: List<String>,
    ) : Disposition {
        init {
            require(tests.isNotEmpty()) { "InTests names at least one test" }
        }

        override fun equals(other: Any?): Boolean = other is InTests && other.tests == tests

        override fun hashCode(): Int = tests.hashCode()

        override fun toString(): String = "InTests($tests)"
    }

    /** Only the real peer or kernel can show it, for [reason]. */
    public class ExternalOnly(
        public val reason: ExternalReason,
    ) : Disposition {
        override fun equals(other: Any?): Boolean = other is ExternalOnly && other.reason == reason

        override fun hashCode(): Int = reason.hashCode()

        override fun toString(): String = "ExternalOnly($reason)"
    }

    /** The case does not apply to us, for [reason]. */
    public class NotApplicable(
        public val reason: NaReason,
    ) : Disposition {
        override fun equals(other: Any?): Boolean = other is NotApplicable && other.reason == reason

        override fun hashCode(): Int = reason.hashCode()

        override fun toString(): String = "NotApplicable($reason)"
    }
}

/** Why a case stays external. Sealed: a new reason is a design decision, not a string. */
public sealed interface ExternalReason {
    /** RFC 9000 transport behaviour owned by quiche, which we do not patch. */
    public object TransportOwnedByQuiche : ExternalReason {
        override fun toString(): String = "TransportOwnedByQuiche"
    }

    /** Throughput, latency or scale: a number only a real run gives. */
    public object Performance : ExternalReason {
        override fun toString(): String = "Performance"
    }

    /** Needs real TCP timing (Nagle, delayed acks, kernel buffers). */
    public object RealTcpTiming : ExternalReason {
        override fun toString(): String = "RealTcpTiming"
    }

    /** Needs a real kernel or NIC (GSO, GRO, ECN marking, path MTU discovery). */
    public object RealKernel : ExternalReason {
        override fun toString(): String = "RealKernel"
    }

    /** Needs another implementation's actual bytes (an interop peer, a browser). */
    public object RealPeer : ExternalReason {
        override fun toString(): String = "RealPeer"
    }

    /** A TLS alert BoringSSL sends or withholds, below anything of ours: only a peer that forges TLS records shows it. */
    public object TlsAlertOwnedByBoringSsl : ExternalReason {
        override fun toString(): String = "TlsAlertOwnedByBoringSsl"
    }

    /** The server takes no 0-RTT by default, so the external suite's 0-RTT case is pending there, not run. */
    public object ZeroRttNotOffered : ExternalReason {
        override fun toString(): String = "ZeroRttNotOffered"
    }
}

/**
 * Where our stack departs from an RFC rule: [rfc] names the rule (`"RFC 9000 §18.2"`), [required] what it demands of an
 * endpoint and [observed] exactly what the stack does instead. Both are the text of the row's verdicts, so a reader sees
 * the gap without running anything, and [Ledger.check] holds [observed] to the row's pinned verdict.
 */
public class Deviation(
    public val rfc: String,
    public val required: String,
    public val observed: String,
) {
    init {
        require(required != observed) { "a deviation whose observed behaviour is the required one is not a deviation: $observed" }
    }

    override fun equals(other: Any?): Boolean =
        other is Deviation && other.rfc == rfc && other.required == required && other.observed == observed

    override fun hashCode(): Int = (31 * rfc.hashCode() + required.hashCode()) * 31 + observed.hashCode()

    override fun toString(): String = "Deviation($rfc: required $required, observed $observed)"
}

/** Why a case does not apply. */
public sealed interface NaReason {
    /** The case exercises a role (client or server) this endpoint does not play. */
    public object RoleNotPlayed : NaReason {
        override fun toString(): String = "RoleNotPlayed"
    }

    /** The case exercises an optional feature this library does not offer. */
    public object FeatureNotOffered : NaReason {
        override fun toString(): String = "FeatureNotOffered"
    }
}

/**
 * Which cases an external suite has, and where each is accounted for. [pinned] is the committed snapshot of the tool's own
 * list; [check] fails the build when an id of it has no entry (a new external case nobody mapped), when an entry names an
 * id the tool does not have, and when an [Disposition.InProcess] entry names a row that is no longer in its table (a row
 * removed, or renamed, without the ledger).
 */
public class Ledger internal constructor(
    public val suite: String,
    public val pinned: Set<CaseId.External>,
    public val entries: Map<CaseId, Disposition>,
) {
    /** One line per disposition kind, for a report. */
    public fun summary(): String {
        val inProcess = entries.values.count { it is Disposition.InProcess || it is Disposition.InRows }
        val deviating = entries.values.count { it is Disposition.Deviates }
        val tests = entries.values.count { it is Disposition.InTests }
        val external = entries.values.count { it is Disposition.ExternalOnly }
        val na = entries.values.count { it is Disposition.NotApplicable }
        return "ledger $suite: ${entries.size} entries, $inProcess in process, $deviating pinned deviations, $tests in existing tests, " +
            "$external external only, $na not applicable"
    }

    /** Throws one [AssertionError] naming every problem, or returns when the ledger is complete and true to [tables]. */
    public fun check(tables: List<ConformanceTable<*>>) {
        val problems = ArrayList<String>()
        for (id in pinned) if (id !in entries) problems += "missing: ${id.source} is in the pinned $suite list and has no ledger entry"
        for ((id, disposition) in entries) {
            if (id is CaseId.External && id !in pinned) problems += "extra: ${id.source} is in the ledger and not in the pinned $suite list"
            if (disposition is Disposition.Deviates) {
                val table = tables.firstOrNull { it.name == disposition.table }
                val row = table?.cases?.firstOrNull { it.id == disposition.row }
                when {
                    table == null -> problems += "${id.source}: no table named ${disposition.table}"
                    row == null ->
                        problems += "${id.source}: table ${disposition.table} has no row ${disposition.row.source} (removed or renamed)"
                    row.verdict.toString() != disposition.deviation.observed ->
                        problems +=
                            "${id.source}: the deviation says the stack does ${disposition.deviation.observed}, the row pins ${row.verdict}"
                }
            }
            if (disposition is Disposition.InRows) {
                val table = tables.firstOrNull { it.name == disposition.table }
                if (table == null) {
                    problems += "${id.source}: no table named ${disposition.table}"
                } else {
                    for (row in disposition.rows) {
                        if (table.cases.none { it.id == row }) {
                            problems += "${id.source}: table ${disposition.table} has no row ${row.source} (removed or renamed)"
                        }
                    }
                }
            }
            if (disposition is Disposition.InProcess) {
                val table = tables.firstOrNull { it.name == disposition.table }
                when {
                    table == null -> problems += "${id.source}: no table named ${disposition.table}"
                    table.cases.none { it.id == disposition.row } ->
                        problems += "${id.source}: table ${disposition.table} has no row ${disposition.row.source} (removed or renamed)"
                }
            }
        }
        if (problems.isNotEmpty()) throw AssertionError("ledger $suite:\n" + problems.joinToString("\n"))
    }
}

/** Builds a [Ledger]. */
public class LedgerBuilder internal constructor(
    private val suite: String,
    private val pinned: Set<CaseId.External>,
) {
    private val entries = LinkedHashMap<CaseId, Disposition>()

    private fun put(
        id: CaseId,
        disposition: Disposition,
    ) {
        require(entries.put(id, disposition) == null) { "ledger $suite: ${id.source} has two entries" }
    }

    /** [id] is covered by the row of the same id in [table]. */
    public fun inProcess(
        table: String,
        id: CaseId,
    ) {
        put(id, Disposition.InProcess(table, id))
    }

    /** [id] is covered by the row [row] of [table]. */
    public fun inProcess(
        table: String,
        id: CaseId,
        row: CaseId,
    ) {
        put(id, Disposition.InProcess(table, row))
    }

    /** [id] is covered together by [rows] of [table]. */
    public fun inRows(
        table: String,
        id: CaseId,
        rows: List<CaseId>,
    ) {
        put(id, Disposition.InRows(table, rows))
    }

    /** [id] is covered by the row [row] of [table], which pins today's behaviour against the RFC's: [deviation]. */
    public fun deviates(
        table: String,
        id: CaseId,
        deviation: Deviation,
        row: CaseId = id,
    ) {
        put(id, Disposition.Deviates(table, row, deviation))
    }

    /** [id] is covered by existing tests that are not table rows, each named `Class#method`. */
    public fun inTests(
        id: CaseId,
        vararg tests: String,
    ) {
        put(id, Disposition.InTests(tests.toList()))
    }

    public fun externalOnly(
        id: CaseId,
        reason: ExternalReason,
    ) {
        put(id, Disposition.ExternalOnly(reason))
    }

    public fun notApplicable(
        id: CaseId,
        reason: NaReason,
    ) {
        put(id, Disposition.NotApplicable(reason))
    }

    internal fun build(): Ledger = Ledger(suite, pinned, entries.toMap())
}

/**
 * The ledger of [suite]; [pinned] is the external tool's own list of case ids (empty for a suite of our own rows, whose
 * [CaseId.Rfc] ids need no pinning).
 */
public fun ledger(
    suite: String,
    pinned: List<CaseId.External> = emptyList(),
    build: LedgerBuilder.() -> Unit,
): Ledger = LedgerBuilder(suite, pinned.toSet()).apply(build).build()

/** The test a module's ledger comes with: subclass it, name the [ledger] and the [tables] it maps, and the build checks it. */
public abstract class LedgerSuite {
    public abstract val ledger: Ledger
    public abstract val tables: List<ConformanceTable<*>>

    @kotlin.test.Test
    @com.ditchoom.sansio.testkit.JupiterTest
    public fun everyExternalCaseIsAccountedForAndEveryInProcessRowExists() {
        ledger.check(tables)
        println(ledger.summary())
    }
}
