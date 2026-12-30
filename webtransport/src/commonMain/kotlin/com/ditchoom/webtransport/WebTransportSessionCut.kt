package com.ditchoom.webtransport

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Unfinished
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where

/**
 * One WebTransport session that ended without being closed by a side of it, in the report of the owner it was opened on: the owner's end cut it, or the peer reset it, or it was lost
 * with its connection ([why]). A session that a side closed is not listed.
 *
 * It says nothing of bytes: the connection below it belongs to somebody else (another scope, or the browser), who alone can count them.
 *
 * ```kotlin given="report: ShutdownReport, log: (String) -> Unit"
 * if (report is ShutdownReport.Incomplete) for (u in report.unfinished) if (u is WebTransportSessionCut) log("${u.at}: ${u.why}")
 * ```
 */
@ExperimentalIoApi
@OptIn(ExperimentalSansIoApi::class)
@Value
class WebTransportSessionCut(
    override val at: Where.Link,
    override val why: UnfinishedWhy,
) : Unfinished {
    override fun describe(out: FactWriter) = Unit
}
