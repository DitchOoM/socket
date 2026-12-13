package com.ditchoom.sansio.testkit.conformance

/** Where one external case is accounted for. Exactly one per pinned id. */
public sealed interface Disposition {
    /** A row of the table named [table] stands for it: the row with id [row] (usually the same id). */
    public data class InProcess(
        public val table: String,
        public val row: CaseId,
        /** Set when the row records that we answer differently from the RFC or the tool: a typed, visible difference. */
        public val deviation: Deviation? = null,
    ) : Disposition

    /** Only the real peer or kernel can show it, for [reason]. */
    public data class ExternalOnly(
        public val reason: ExternalReason,
    ) : Disposition

    /** The case does not apply to us, for [reason]. */
    public data class NotApplicable(
        public val reason: NaReason,
    ) : Disposition
}

/** How a row's verdict differs, on purpose, from what the RFC or the external tool names. Sealed: a new kind is a design decision. */
public sealed interface Deviation {
    /** We fail the connection where the RFC asks for a stream error: stricter, never laxer, and the tool accepts it. */
    public data object ConnectionErrorForStreamError : Deviation
}

/** Why a case stays external. Sealed: a new reason is a design decision, not a string. */
public sealed interface ExternalReason {
    /** RFC 9000 transport behaviour owned by quiche, which we do not patch. */
    public data object TransportOwnedByQuiche : ExternalReason

    /** Throughput, latency or scale: a number only a real run gives. */
    public data object Performance : ExternalReason

    /** Needs real TCP timing (Nagle, delayed acks, kernel buffers). */
    public data object RealTcpTiming : ExternalReason

    /** Needs a real kernel or NIC (GSO, GRO, ECN marking, path MTU discovery). */
    public data object RealKernel : ExternalReason

    /** Needs another implementation's actual bytes (an interop peer, a browser). */
    public data object RealPeer : ExternalReason

    /** Will be in process once the packet injector exists; until then the external run is the only proof. */
    public data object PacketInjectorPending : ExternalReason

    /** The in-process row is owed and not written yet: the external run is the only proof until it is (a named debt, not a pass). */
    public data object RowOwed : ExternalReason
}

/** Why a case does not apply. */
public sealed interface NaReason {
    /** The case exercises a role (client or server) this endpoint does not play. */
    public data object RoleNotPlayed : NaReason

    /** The case exercises an optional feature this library does not offer. */
    public data object FeatureNotOffered : NaReason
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
        val inProcess = entries.values.count { it is Disposition.InProcess }
        val external = entries.values.count { it is Disposition.ExternalOnly }
        val na = entries.values.count { it is Disposition.NotApplicable }
        return "ledger $suite: ${entries.size} entries, $inProcess in process, $external external only, $na not applicable"
    }

    /** Throws one [AssertionError] naming every problem, or returns when the ledger is complete and true to [tables]. */
    public fun check(tables: List<ConformanceTable<*>>) {
        val problems = ArrayList<String>()
        for (id in pinned) if (id !in entries) problems += "missing: ${id.source} is in the pinned $suite list and has no ledger entry"
        for ((id, disposition) in entries) {
            if (id is CaseId.External && id !in pinned) problems += "extra: ${id.source} is in the ledger and not in the pinned $suite list"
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
        deviation: Deviation? = null,
    ) {
        put(id, Disposition.InProcess(table, row, deviation))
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
