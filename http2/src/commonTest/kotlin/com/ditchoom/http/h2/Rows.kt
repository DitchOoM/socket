package com.ditchoom.http.h2

import com.ditchoom.http.Method
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.H2SpecGroup

/** One row of the H2 table: the bytes a server sends after its preface with stream 1 open (a GET), and how the client must end. */
internal class Row(
    val id: CaseId,
    val bytes: ByteArray,
    val outcome: Outcome,
    val hello: ByteArray = serverHello,
    val method: Method = Method.Get,
) {
    /** "6.1 DATA on stream 0" is RFC 9113 section 6.1; "7541 2.3.3 index 0" is RFC 7541 section 2.3.3. */
    constructor(section: String, bytes: ByteArray, outcome: Outcome, hello: ByteArray = serverHello) :
        this(rfcId(section), bytes, outcome, hello)

    val label: String get() = id.source
}

/** The id of a rule row of our own, from its "section rule" label. */
internal fun rfcId(section: String): CaseId.Rfc =
    section.split(" ", limit = 3).let { parts ->
        if (parts[0] == "7541") {
            val rest = section.removePrefix("7541 ").split(" ", limit = 2)
            CaseId.Rfc(7541, rest[0], rest[1])
        } else {
            CaseId.Rfc(9113, parts[0], section.removePrefix(parts[0] + " "))
        }
    }

/** h2spec's own id for the case of the client run. */
internal fun client(
    section: String,
    number: Int,
): CaseId.H2Spec = CaseId.H2Spec(H2SpecGroup.Client, section, number)

/** h2spec's own id for the case of the server run's generic group. */
internal fun generic(
    section: String,
    number: Int,
): CaseId.H2Spec = CaseId.H2Spec(H2SpecGroup.Generic, section, number)
