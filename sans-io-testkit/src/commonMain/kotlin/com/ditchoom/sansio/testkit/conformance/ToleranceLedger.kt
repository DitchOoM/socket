@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.sansio.testkit.conformance

import com.ditchoom.sansio.Conformance
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.PeerPolicy
import com.ditchoom.sansio.Violation

/**
 * The ledger of one protocol's leniency, the guard that a leniency cannot become a default or lose its test:
 * every leaf has a unique path; every [com.ditchoom.sansio.Tolerable] leaf has a lenient row ([lenientRows], the leaves
 * a table's lenient column pins) and nothing else has one; the settings' default policy tolerates nothing.
 */
public fun <V : Violation> checkToleranceLedger(
    conformance: Conformance<V>,
    lenientRows: Collection<Violation>,
    defaultPolicy: PeerPolicy<V>,
) {
    val failures = ArrayList<String>()
    val paths = HashSet<String>()
    for (leaf in conformance.leaves) if (!paths.add(leaf.path)) failures += "duplicate path ${leaf.path}"
    for (leaf in conformance.tolerable) {
        if (lenientRows.none { it === leaf }) failures += "${leaf.path} is Tolerable but no lenient row pins it"
    }
    for (leaf in lenientRows) {
        if (conformance.tolerable.none { it === leaf }) failures += "${leaf.path} has a lenient row but is not Tolerable"
    }
    val held = defaultPolicy.tolerance.leaves
    if (held.isNotEmpty()) failures += "the default tolerates ${held.map { it.path }}"
    if (failures.isNotEmpty()) throw AssertionError("${conformance.protocol} tolerance ledger:\n" + failures.joinToString("\n"))
}
